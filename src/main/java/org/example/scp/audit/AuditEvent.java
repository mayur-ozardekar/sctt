package org.example.scp.audit;

import com.fasterxml.jackson.annotation.JsonInclude;
import java.time.Instant;
import java.util.List;
import java.util.Map;

/**
 * Immutable audit event captured for every GraphQL operation. PII fields (e.g. arguments) are
 * intentionally kept as an opaque map so the downstream masking step can redact them before
 * persistence.
 *
 * <p>{@code userIdHash} stores {@code SHA-256(salt + rawUserId)} — events for the same user are
 * correlatable in OpenSearch without exposing the raw identifier in the audit store.
 *
 * <p>{@code previousEventHash} carries the SHA-256 digest of the preceding event's canonical
 * payload, forming a tamper-evident hash chain. Any deletion, insertion, or modification of events
 * in the archive breaks the chain at that point.
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record AuditEvent(
    String eventId,
    Instant timestamp,
    String userIdHash, // SHA-256(salt + rawUserId) — correlatable, not reversible
    String sessionId,
    String ipAddress,
    String deviceId,
    String operationType, // QUERY | MUTATION | SUBSCRIPTION
    String operationName,
    Map<String, Object> arguments,
    List<String> permissions,
    boolean mfaVerified,
    String jwtSubject,
    String previousEventHash) { // SHA-256 of previous event payload for hash chaining
  public static Builder builder() {
    return new Builder();
  }

  public static final class Builder {
    private String eventId;
    private Instant timestamp;
    private String userIdHash;
    private String sessionId;
    private String ipAddress;
    private String deviceId;
    private String operationType;
    private String operationName;
    private Map<String, Object> arguments;
    private List<String> permissions;
    private boolean mfaVerified;
    private String jwtSubject;
    private String previousEventHash;

    public Builder eventId(String v) {
      this.eventId = v;
      return this;
    }

    public Builder timestamp(Instant v) {
      this.timestamp = v;
      return this;
    }

    public Builder userIdHash(String v) {
      this.userIdHash = v;
      return this;
    }

    public Builder sessionId(String v) {
      this.sessionId = v;
      return this;
    }

    public Builder ipAddress(String v) {
      this.ipAddress = v;
      return this;
    }

    public Builder deviceId(String v) {
      this.deviceId = v;
      return this;
    }

    public Builder operationType(String v) {
      this.operationType = v;
      return this;
    }

    public Builder operationName(String v) {
      this.operationName = v;
      return this;
    }

    public Builder arguments(Map<String, Object> v) {
      this.arguments = v;
      return this;
    }

    public Builder permissions(List<String> v) {
      this.permissions = v;
      return this;
    }

    public Builder mfaVerified(boolean v) {
      this.mfaVerified = v;
      return this;
    }

    public Builder jwtSubject(String v) {
      this.jwtSubject = v;
      return this;
    }

    public Builder previousEventHash(String v) {
      this.previousEventHash = v;
      return this;
    }

    public AuditEvent build() {
      return new AuditEvent(
          eventId,
          timestamp,
          userIdHash,
          sessionId,
          ipAddress,
          deviceId,
          operationType,
          operationName,
          arguments,
          permissions,
          mfaVerified,
          jwtSubject,
          previousEventHash);
    }
  }
}
