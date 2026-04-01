package org.example.scp.audit;

import io.jsonwebtoken.Claims;
import io.jsonwebtoken.JwtException;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.security.Keys;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.List;
import java.util.Optional;
import javax.crypto.SecretKey;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * Extracts audit-relevant claims from a Bearer JWT without making a network call. All claim parsing
 * is done in O(1) memory — we never deserialize the full user object.
 *
 * <p>Expected custom claims in the JWT payload: - "uid" : internal user identifier - "sid" :
 * session identifier - "permissions" : string array of granted permissions - "mfa" : boolean — true
 * when MFA was verified for this session
 */
@Component
public class JwtPermissionExtractor {

  private static final Logger log = LoggerFactory.getLogger(JwtPermissionExtractor.class);

  private static final String CLAIM_USER_ID = "uid";
  private static final String CLAIM_SESSION_ID = "sid";
  private static final String CLAIM_PERMISSIONS = "permissions";
  private static final String CLAIM_MFA = "mfa";

  private final SecretKey signingKey;

  public JwtPermissionExtractor(
      @Value("${audit.jwt.secret:changeme-32-char-secret-key!!}") String secret) {
    this.signingKey = Keys.hmacShaKeyFor(secret.getBytes(StandardCharsets.UTF_8));
  }

  /**
   * Parses the raw Authorization header value (e.g. "Bearer eyJ..."). Returns empty if the token is
   * absent, malformed, or signature-invalid. Designed to be non-throwing so the interceptor can
   * still emit a partial audit event for unauthenticated / bad-token requests.
   */
  public Optional<JwtAuditContext> extract(String authorizationHeader) {
    if (authorizationHeader == null || !authorizationHeader.startsWith("Bearer ")) {
      return Optional.empty();
    }

    String token = authorizationHeader.substring(7).strip();
    try {
      Claims claims =
          Jwts.parser().verifyWith(signingKey).build().parseSignedClaims(token).getPayload();

      String subject = claims.getSubject();
      String userId = claims.get(CLAIM_USER_ID, String.class);
      String sessionId = claims.get(CLAIM_SESSION_ID, String.class);
      boolean mfa = Boolean.TRUE.equals(claims.get(CLAIM_MFA, Boolean.class));

      @SuppressWarnings("unchecked")
      List<String> permissions =
          Optional.ofNullable((List<String>) claims.get(CLAIM_PERMISSIONS))
              .map(Collections::unmodifiableList)
              .orElse(Collections.emptyList());

      return Optional.of(new JwtAuditContext(subject, userId, sessionId, permissions, mfa));

    } catch (JwtException | IllegalArgumentException ex) {
      log.warn("Audit: JWT parse failed — {}", ex.getMessage());
      return Optional.empty();
    }
  }
}
