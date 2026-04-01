package org.example.scp.audit;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;

import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.security.Keys;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import javax.crypto.SecretKey;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.graphql.server.WebGraphQlInterceptor;
import org.springframework.graphql.server.WebGraphQlRequest;
import org.springframework.graphql.server.WebGraphQlResponse;
import org.springframework.graphql.support.DefaultGraphQlRequest;
import org.springframework.http.HttpHeaders;
import reactor.core.publisher.Mono;

/**
 * Performance / load test for the GraphQL Audit Interceptor.
 *
 * <p>Simulates concurrent GraphQL requests, measures: - Throughput (requests per second) -
 * Interceptor overhead (wall-clock latency added per request) - Drop rate under sustained load
 *
 * <p>Uses virtual threads (Java 21 Loom) to model the ECS Fargate environment.
 *
 * <p><strong>Scope note:</strong> this test measures only the in-process hot path: JWT parsing, PII
 * masking, AuditEvent construction, and enqueue into the in-memory {@code ArrayBlockingQueue}. It
 * does <em>not</em> include Kinesis I/O latency (the {@code writeToSink} step uses a log statement
 * as a stub). Results therefore reflect the overhead added to the GraphQL request path, not full
 * end-to-end audit pipeline throughput. See {@code PERFORMANCE.md} for a discussion of how these
 * numbers translate to production estimates.
 *
 * <p>Per-request latency samples are recorded in a pre-allocated {@code long[]} array to compute
 * <strong>p99 latency</strong> in addition to average. Average latency is misleading at scale — p99
 * is the production-relevant SLA number.
 */
class AuditInterceptorLoadTest {

  private static final String SECRET = "changeme-32-char-secret-key!!###";
  private static final SecretKey KEY = Keys.hmacShaKeyFor(SECRET.getBytes(StandardCharsets.UTF_8));

  private static final int TOTAL_REQUESTS = 50_000;

  private JwtPermissionExtractor extractor;
  private PiiMaskingService masking;
  private AuditEventDispatcher dispatcher;
  private HashChainService hashChain;
  private GraphQlAuditInterceptor interceptor;

  @BeforeEach
  void setUp() {
    extractor = new JwtPermissionExtractor(SECRET);
    masking = new PiiMaskingService();
    dispatcher = new AuditEventDispatcher();
    hashChain = new HashChainService();
    interceptor =
        new GraphQlAuditInterceptor(extractor, masking, dispatcher, hashChain, "test-salt");
  }

  @AfterEach
  void tearDown() throws InterruptedException {
    dispatcher.shutdown();
    TimeUnit.MILLISECONDS.sleep(300);
  }

  @Test
  void interceptorSustains50kRequestsWithLowOverhead() throws InterruptedException {
    String token = buildToken();
    WebGraphQlInterceptor.Chain chain = req -> Mono.just(mock(WebGraphQlResponse.class));

    // Pre-allocate a sample array for p99 calculation.
    // AtomicInteger tracks the write cursor so concurrent threads write to distinct slots.
    long[] latencySamples = new long[TOTAL_REQUESTS];
    AtomicInteger sampleCursor = new AtomicInteger(0);

    CountDownLatch latch = new CountDownLatch(TOTAL_REQUESTS);
    AtomicLong totalNanos = new AtomicLong(0);
    AtomicLong errors = new AtomicLong(0);

    ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor();
    long wallStart = System.nanoTime();

    for (int i = 0; i < TOTAL_REQUESTS; i++) {
      final int idx = i;
      pool.submit(
          () -> {
            try {
              WebGraphQlRequest req = buildRequest(token, idx);
              long t0 = System.nanoTime();
              interceptor.intercept(req, chain).block();
              long elapsed = System.nanoTime() - t0;
              totalNanos.addAndGet(elapsed);
              latencySamples[sampleCursor.getAndIncrement()] = elapsed;
            } catch (Exception e) {
              errors.incrementAndGet();
            } finally {
              latch.countDown();
            }
          });
    }

    boolean finished = latch.await(30, TimeUnit.SECONDS);
    long wallMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - wallStart);
    pool.shutdown();

    TimeUnit.MILLISECONDS.sleep(1000);

    double rps = TOTAL_REQUESTS / (wallMs / 1000.0);
    double avgLatencyMicros = (totalNanos.get() / (double) TOTAL_REQUESTS) / 1_000.0;
    long dropped = dispatcher.getDroppedCount();
    long dispatched = dispatcher.getDispatchedCount();

    // Compute p99 from sorted samples
    Arrays.sort(latencySamples);
    int p99Index = (int) Math.ceil(0.99 * TOTAL_REQUESTS) - 1;
    double p99LatencyMicros = latencySamples[p99Index] / 1_000.0;

    System.out.println("=== AUDIT INTERCEPTOR LOAD TEST RESULTS ===");
    System.out.printf("  Total requests   : %,d%n", TOTAL_REQUESTS);
    System.out.printf("  Wall time        : %,d ms%n", wallMs);
    System.out.printf("  Throughput (RPS) : %.0f req/s%n", rps);
    System.out.printf("  Avg latency      : %.1f µs/req%n", avgLatencyMicros);
    System.out.printf("  p99 latency      : %.1f µs/req%n", p99LatencyMicros);
    System.out.printf("  Events dispatched: %,d%n", dispatched);
    System.out.printf("  Events dropped   : %,d%n", dropped);
    System.out.printf("  Errors           : %,d%n", errors.get());
    System.out.println("===========================================");

    assertTrue(finished, "Load test timed out — not all requests completed in 30s");
    assertEquals(0, errors.get(), "Unexpected errors during load test");
    assertEquals(0, dropped, "Events were dropped — queue may be undersized");
    // RPS is hardware-dependent and printed above for reference — not asserted
    assertTrue(
        avgLatencyMicros < 20_000, "Avg interceptor latency too high: " + avgLatencyMicros + " µs");
    // p99 SLA — worst 1% of requests must still complete under 100ms
    assertTrue(
        p99LatencyMicros < 100_000,
        "p99 interceptor latency too high: " + p99LatencyMicros + " µs");
  }

  // ---- helpers ----

  private WebGraphQlRequest buildRequest(String token, int idx) {
    HttpHeaders headers = new HttpHeaders();
    headers.set(HttpHeaders.AUTHORIZATION, "Bearer " + token);
    headers.set("X-Device-Id", "device-load-" + (idx % 100));
    headers.set("X-Forwarded-For", "10.0." + (idx % 256) + ".1");

    String doc = "query { loadPortfolio(portfolioId: \"p-" + idx + "\") { id } }";
    Map<String, Object> vars = Map.of("portfolioId", "p-" + idx);

    DefaultGraphQlRequest graphQlRequest =
        new DefaultGraphQlRequest(doc, "loadPortfolio", vars, Map.of());

    return new WebGraphQlRequest(
        URI.create("/graphql"),
        headers,
        null,
        null,
        Map.of(),
        graphQlRequest,
        "req-" + idx,
        Locale.ENGLISH);
  }

  private String buildToken() {
    return Jwts.builder()
        .subject("sub-load")
        .claim("uid", "user-load")
        .claim("sid", "session-load")
        .claim("permissions", List.of("READ_PORTFOLIO", "FINANCE_ADMIN"))
        .claim("mfa", true)
        .expiration(new Date(System.currentTimeMillis() + 600_000))
        .signWith(KEY)
        .compact();
  }
}
