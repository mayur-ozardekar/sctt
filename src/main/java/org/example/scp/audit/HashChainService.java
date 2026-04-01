package org.example.scp.audit;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.concurrent.atomic.AtomicReference;
import org.springframework.stereotype.Component;

/**
 * Maintains an in-process hash chain across consecutive {@link AuditEvent} records.
 *
 * <p>Each event records a SHA-256 digest of the <em>previous</em> event's canonical payload. An
 * auditor can walk the chain forward to detect any deletion, insertion, or modification of events
 * in the archive — any tampering breaks the chain at that point.
 *
 * <p>Injected into {@link GraphQlAuditInterceptor} so every {@code AuditEvent} carries a {@code
 * previousEventHash} before being handed to the dispatcher.
 *
 * <p><strong>Chain seed:</strong> The very first event in a JVM lifetime uses the sentinel value
 * {@code "CHAIN_START"} as its predecessor hash, making the anchor explicit and detectable.
 *
 * <p><strong>Production note:</strong> this in-process chain covers events within a single JVM
 * instance. For a multi-node / multi-shard environment the chain should be anchored per Kinesis
 * shard (each shard maintains an independent ordered sequence). The last confirmed hash per shard
 * should be persisted in DynamoDB so it survives restarts.
 */
@Component
public class HashChainService {

  static final String CHAIN_START = "CHAIN_START";

  private final AtomicReference<String> lastHash = new AtomicReference<>(CHAIN_START);

  /**
   * Computes the SHA-256 digest of {@code canonicalPayload}, stores it as the new chain head, and
   * returns the <em>previous</em> hash that the caller should record on the event.
   *
   * <p>The typical call sequence in the interceptor is:
   *
   * <pre>{@code
   * String prevHash = hashChain.advance(canonicalPayload);
   * AuditEvent event = AuditEvent.builder()
   *     ...
   *     .previousEventHash(prevHash)
   *     .build();
   * }</pre>
   *
   * @param canonicalPayload the stable string representation of the current event (e.g. JSON) that
   *     will be hashed and stored as {@code lastHash} for the <em>next</em> event.
   * @return the hash that was the chain head before this call — to be stored as {@code
   *     previousEventHash} on the current event.
   */
  public String advance(String canonicalPayload) {
    String newHash = sha256Hex(canonicalPayload);
    return lastHash.getAndSet(newHash);
  }

  /** Returns the current chain head without advancing it. Useful for verification and testing. */
  public String currentHash() {
    return lastHash.get();
  }

  static String sha256Hex(String input) {
    try {
      MessageDigest digest = MessageDigest.getInstance("SHA-256");
      byte[] bytes = digest.digest(input.getBytes(StandardCharsets.UTF_8));
      return HexFormat.of().formatHex(bytes);
    } catch (NoSuchAlgorithmException e) {
      // SHA-256 is mandated by the Java SE spec — this can never happen.
      throw new IllegalStateException("SHA-256 not available", e);
    }
  }
}
