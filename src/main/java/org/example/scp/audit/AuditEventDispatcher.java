package org.example.scp.audit;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import jakarta.annotation.PreDestroy;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * Asynchronous dispatcher that decouples the hot GraphQL request path from the I/O-bound write
 * path.
 *
 * <p>Architecture note: In production this would publish to Amazon Kinesis Data Streams via the KPL
 * (Kinesis Producer Library) or AWS SDK v2 async client. Here we use a bounded in-memory queue +
 * virtual-thread worker to demonstrate the same back-pressure and non-blocking semantics without an
 * AWS dependency in the reference implementation.
 *
 * <p>Back-pressure policy: If the queue is full (logging sink slower than ingest) the event is
 * dropped and a metric is incremented. For zero-loss logging, replace offer() with put() and size
 * the queue conservatively, or use DLQ.
 *
 * <p>{@link #shutdown()} is annotated with {@link PreDestroy} so Spring calls it on context close
 * (SIGTERM / graceful shutdown). The drain worker is given up to 5 seconds to flush in-flight
 * events before the JVM exits, preventing silent event loss on pod termination.
 */
@Component
public class AuditEventDispatcher {

  private static final Logger log = LoggerFactory.getLogger(AuditEventDispatcher.class);
  private static final int QUEUE_CAPACITY = 100_000;
  private static final long SHUTDOWN_TIMEOUT_SECONDS = 5;

  private final BlockingQueue<AuditEvent> queue = new ArrayBlockingQueue<>(QUEUE_CAPACITY);
  private final ObjectMapper mapper;
  private final AtomicLong droppedCount = new AtomicLong();
  private final AtomicLong dispatchedCount = new AtomicLong();
  private final ExecutorService worker;

  public AuditEventDispatcher() {
    this.mapper = new ObjectMapper().registerModule(new JavaTimeModule());
    this.worker = Executors.newVirtualThreadPerTaskExecutor();
    worker.submit(this::drainLoop);
  }

  /**
   * Non-blocking enqueue. Returns immediately; the caller (GraphQL interceptor) is never blocked by
   * logging latency.
   */
  public void dispatch(AuditEvent event) {
    if (!queue.offer(event)) {
      droppedCount.incrementAndGet();
      log.warn(
          "Audit queue full — event dropped for operation '{}' by user '{}'",
          event.operationName(),
          event.userIdHash());
    }
  }

  public long getDroppedCount() {
    return droppedCount.get();
  }

  public long getDispatchedCount() {
    return dispatchedCount.get();
  }

  public int getQueueSize() {
    return queue.size();
  }

  /**
   * Graceful shutdown hook — drains the remaining queue before the JVM exits. Called automatically
   * by Spring on context close (SIGTERM). Waits up to {@value #SHUTDOWN_TIMEOUT_SECONDS} seconds
   * for the worker to finish flushing in-flight events.
   */
  @PreDestroy
  public void shutdown() {
    log.info("AuditEventDispatcher shutting down — draining {} remaining events", queue.size());
    worker.shutdown();
    try {
      if (!worker.awaitTermination(SHUTDOWN_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
        log.warn(
            "AuditEventDispatcher drain timed out after {}s — {} events may be lost",
            SHUTDOWN_TIMEOUT_SECONDS,
            queue.size());
        worker.shutdownNow();
      }
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      worker.shutdownNow();
    }
  }

  private void drainLoop() {
    while (!Thread.currentThread().isInterrupted()) {
      try {
        AuditEvent event = queue.take();
        writeToSink(event);
        dispatchedCount.incrementAndGet();
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        // Drain remaining events synchronously before exit
        AuditEvent remaining;
        while ((remaining = queue.poll()) != null) {
          writeToSink(remaining);
          dispatchedCount.incrementAndGet();
        }
      }
    }
  }

  /**
   * Simulates writing to Kinesis / S3 / CloudWatch Logs. Replace with actual AWS SDK calls in
   * production.
   */
  private void writeToSink(AuditEvent event) {
    try {
      String json = mapper.writeValueAsString(event);
      log.info("[AUDIT] {}", json);
    } catch (JsonProcessingException e) {
      log.error("Audit serialisation error for event {}: {}", event.eventId(), e.getMessage());
    }
  }
}
