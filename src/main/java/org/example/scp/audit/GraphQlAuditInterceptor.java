package org.example.scp.audit;

import graphql.language.Document;
import graphql.language.OperationDefinition;
import graphql.parser.Parser;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import org.jspecify.annotations.NonNull;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.graphql.server.WebGraphQlInterceptor;
import org.springframework.graphql.server.WebGraphQlRequest;
import org.springframework.graphql.server.WebGraphQlResponse;
import org.springframework.http.HttpHeaders;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;

/**
 * WebGraphQlInterceptor — runs for every GraphQL request before execution.
 *
 * <p>Responsibilities: 1. Extract JWT claims (userId, sessionId, permissions, MFA flag). 2. Capture
 * request metadata (IP, Device-ID, operation name/type). 3. Mask PII in operation arguments. 4.
 * Dispatch an AuditEvent asynchronously (fire-and-forget).
 *
 * <p>Non-goals: - Authentication / authorization enforcement (handled upstream by API GW / Spring
 * Security). - Blocking the response path — dispatch is non-blocking.
 *
 * <p>Operation type is resolved via graphql-java {@link Parser} so documents that start with a
 * comment (e.g. {@code # foo\nmutation {...}}) are classified correctly instead of falling back to
 * QUERY due to naive prefix matching.
 *
 * <p>Anonymous operations (no operationName) default to {@code "anonymous"} instead of propagating
 * null into the AuditEvent / OpenSearch mapping.
 *
 * <p>Every event carries {@code previousEventHash} — the SHA-256 digest of the preceding event's
 * canonical payload — maintained by {@link HashChainService}.
 *
 * <p>{@code userId} is stored as {@code SHA-256(userIdHashSalt + rawUserId)} so events for the same
 * user are correlatable in OpenSearch without exposing the raw identifier.
 */
@Component
public class GraphQlAuditInterceptor implements WebGraphQlInterceptor {

  private static final Logger log = LoggerFactory.getLogger(GraphQlAuditInterceptor.class);

  private static final String HEADER_AUTHORIZATION = "Authorization";
  private static final String HEADER_DEVICE_ID = "X-Device-Id";
  private static final String HEADER_FORWARDED_FOR = "X-Forwarded-For";

  private final JwtPermissionExtractor jwtExtractor;
  private final PiiMaskingService piiMasking;
  private final AuditEventDispatcher dispatcher;
  private final HashChainService hashChain;
  private final String userIdHashSalt;

  public GraphQlAuditInterceptor(
      JwtPermissionExtractor jwtExtractor,
      PiiMaskingService piiMasking,
      AuditEventDispatcher dispatcher,
      HashChainService hashChain,
      @Value("${audit.userid.hash.salt:default-change-in-prod}") String userIdHashSalt) {
    this.jwtExtractor = jwtExtractor;
    this.piiMasking = piiMasking;
    this.dispatcher = dispatcher;
    this.hashChain = hashChain;
    this.userIdHashSalt = userIdHashSalt;
  }

  @Override
  public Mono<WebGraphQlResponse> intercept(
      @NonNull WebGraphQlRequest request, @NonNull Chain chain) {
    AuditEvent event = buildEvent(request);
    dispatcher.dispatch(event);
    return chain.next(request);
  }

  private AuditEvent buildEvent(WebGraphQlRequest request) {
    HttpHeaders headers = request.getHeaders();

    String authHeader = headers.getFirst(HEADER_AUTHORIZATION);
    String deviceId = headers.getFirst(HEADER_DEVICE_ID);
    String ipAddress = resolveIp(headers);

    JwtAuditContext jwt =
        jwtExtractor
            .extract(authHeader)
            .orElse(new JwtAuditContext(null, "anonymous", null, java.util.List.of(), false));

    Map<String, Object> variables = request.getVariables();
    Map<String, Object> maskedArgs = piiMasking.mask(variables);

    String operationType = resolveOperationType(request.getDocument());

    // null operationName (anonymous operations) defaults to "anonymous"
    String operationName =
        request.getOperationName() != null ? request.getOperationName() : "anonymous";

    // Hash userId with salt so events are correlatable without exposing the raw identifier
    String rawUserId = jwt.userId() != null ? jwt.userId() : "anonymous";
    String userIdHash = HashChainService.sha256Hex(userIdHashSalt + rawUserId);

    // Build a canonical payload string to advance the hash chain.
    // Uses eventId + timestamp + userIdHash + operationName as the stable key.
    // In production, use the full serialized JSON of the event (after PII masking).
    String eventId = UUID.randomUUID().toString();
    Instant timestamp = Instant.now();
    String canonicalPayload = eventId + "|" + timestamp + "|" + userIdHash + "|" + operationName;
    String previousHash = hashChain.advance(canonicalPayload);

    return AuditEvent.builder()
        .eventId(eventId)
        .timestamp(timestamp)
        .userIdHash(userIdHash)
        .sessionId(jwt.sessionId())
        .ipAddress(ipAddress)
        .deviceId(deviceId)
        .operationType(operationType)
        .operationName(operationName)
        .arguments(maskedArgs)
        .permissions(jwt.permissions())
        .mfaVerified(jwt.mfaVerified())
        .jwtSubject(jwt.subject())
        .previousEventHash(previousHash)
        .build();
  }

  private String resolveIp(HttpHeaders headers) {
    String forwarded = headers.getFirst(HEADER_FORWARDED_FOR);
    if (forwarded != null && !forwarded.isBlank()) {
      return forwarded.split(",")[0].strip();
    }
    return "unknown";
  }

  /**
   * Resolves operation type via graphql-java {@link Parser} rather than naive string-prefix
   * matching. A document starting with a comment such as {@code # note\nmutation { ... }} is
   * correctly classified as {@code MUTATION}.
   */
  private String resolveOperationType(String document) {
    if (document == null || document.isBlank()) return "UNKNOWN";
    try {
      Document parsed = Parser.parse(document);
      return parsed.getDefinitions().stream()
          .filter(d -> d instanceof OperationDefinition)
          .map(d -> (OperationDefinition) d)
          .findFirst()
          .map(op -> op.getOperation().name())
          .orElse("UNKNOWN");
    } catch (Exception e) {
      log.debug("GraphQL document parse failed for operation type resolution: {}", e.getMessage());
      return "UNKNOWN";
    }
  }
}
