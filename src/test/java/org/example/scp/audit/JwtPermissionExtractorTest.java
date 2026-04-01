package org.example.scp.audit;

import static org.junit.jupiter.api.Assertions.*;

import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.security.Keys;
import java.nio.charset.StandardCharsets;
import java.util.Date;
import java.util.List;
import java.util.Optional;
import javax.crypto.SecretKey;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class JwtPermissionExtractorTest {

  private static final String SECRET = "changeme-32-char-secret-key!!###";
  private JwtPermissionExtractor extractor;
  private SecretKey key;

  @BeforeEach
  void setUp() {
    extractor = new JwtPermissionExtractor(SECRET);
    key = Keys.hmacShaKeyFor(SECRET.getBytes(StandardCharsets.UTF_8));
  }

  @Test
  void extractsAllClaimsFromValidToken() {
    String token =
        Jwts.builder()
            .subject("sub-123")
            .claim("uid", "user-456")
            .claim("sid", "session-789")
            .claim("permissions", List.of("FINANCE_ADMIN", "READ_PORTFOLIO"))
            .claim("mfa", true)
            .expiration(new Date(System.currentTimeMillis() + 60_000))
            .signWith(key)
            .compact();

    Optional<JwtAuditContext> result = extractor.extract("Bearer " + token);

    assertTrue(result.isPresent());
    JwtAuditContext ctx = result.get();
    assertEquals("sub-123", ctx.subject());
    assertEquals("user-456", ctx.userId());
    assertEquals("session-789", ctx.sessionId());
    assertTrue(ctx.mfaVerified());
    assertEquals(2, ctx.permissions().size());
    assertTrue(ctx.permissions().contains("FINANCE_ADMIN"));
  }

  @Test
  void returnsEmptyForMissingHeader() {
    assertTrue(extractor.extract(null).isEmpty());
    assertTrue(extractor.extract("").isEmpty());
    assertTrue(extractor.extract("Basic sometoken").isEmpty());
  }

  @Test
  void returnsEmptyForTamperedToken() {
    String token =
        Jwts.builder()
            .subject("sub-123")
            .expiration(new Date(System.currentTimeMillis() + 60_000))
            .signWith(key)
            .compact();

    String tampered = token.substring(0, token.lastIndexOf('.') + 1) + "invalidsignature";
    assertTrue(extractor.extract("Bearer " + tampered).isEmpty());
  }

  @Test
  void returnsEmptyForTokenSignedWithDifferentKey() {
    String differentSecret = "different-32-char-secret-key!!!!";
    SecretKey differentKey = Keys.hmacShaKeyFor(differentSecret.getBytes(StandardCharsets.UTF_8));

    String tokenSignedWithDifferentKey =
        Jwts.builder()
            .subject("sub-attacker")
            .claim("uid", "user-attacker")
            .claim("permissions", List.of("FINANCE_ADMIN"))
            .claim("mfa", true)
            .expiration(new Date(System.currentTimeMillis() + 60_000))
            .signWith(differentKey)
            .compact();

    // The token is structurally valid and not expired, but signed with the wrong key
    assertTrue(
        extractor.extract("Bearer " + tokenSignedWithDifferentKey).isEmpty(),
        "Token signed with a different key must be rejected");
  }

  @Test
  void returnsEmptyForExpiredToken() {
    String token =
        Jwts.builder()
            .subject("expired")
            .expiration(new Date(System.currentTimeMillis() - 1000))
            .signWith(key)
            .compact();

    assertTrue(extractor.extract("Bearer " + token).isEmpty());
  }

  @Test
  void mfaDefaultsFalseWhenClaimAbsent() {
    String token =
        Jwts.builder()
            .subject("sub-no-mfa")
            .expiration(new Date(System.currentTimeMillis() + 60_000))
            .signWith(key)
            .compact();

    Optional<JwtAuditContext> result = extractor.extract("Bearer " + token);
    assertTrue(result.isPresent());
    assertFalse(result.get().mfaVerified());
  }
}
