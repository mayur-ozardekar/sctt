package org.example.scp.audit;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.security.Keys;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import javax.crypto.SecretKey;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.graphql.server.WebGraphQlInterceptor;
import org.springframework.graphql.server.WebGraphQlRequest;
import org.springframework.graphql.server.WebGraphQlResponse;
import org.springframework.graphql.support.DefaultGraphQlRequest;
import org.springframework.http.HttpHeaders;
import reactor.core.publisher.Mono;

class GraphQlAuditInterceptorTest {

  private static final String SECRET = "changeme-32-char-secret-key!!###";
  private static final SecretKey KEY = Keys.hmacShaKeyFor(SECRET.getBytes(StandardCharsets.UTF_8));

  private static final String TEST_SALT = "test-salt";

  private final JwtPermissionExtractor extractor = new JwtPermissionExtractor(SECRET);
  private final PiiMaskingService masking = new PiiMaskingService();
  private final AuditEventDispatcher dispatcher = mock(AuditEventDispatcher.class);
  private final HashChainService hashChain = new HashChainService();
  private final GraphQlAuditInterceptor interceptor =
      new GraphQlAuditInterceptor(extractor, masking, dispatcher, hashChain, TEST_SALT);

  @Test
  void dispatchesAuditEventOnEachRequest() {
    WebGraphQlRequest request =
        makeRequest(
            "query { loadPortfolio(portfolioId: \"p1\") { id } }",
            "loadPortfolio",
            Map.of("portfolioId", "p1"),
            bearerToken(List.of("READ_PORTFOLIO"), true));

    WebGraphQlInterceptor.Chain chain = mock(WebGraphQlInterceptor.Chain.class);
    when(chain.next(any())).thenReturn(Mono.just(mock(WebGraphQlResponse.class)));

    interceptor.intercept(request, chain).block();

    ArgumentCaptor<AuditEvent> captor = ArgumentCaptor.forClass(AuditEvent.class);
    verify(dispatcher).dispatch(captor.capture());

    AuditEvent event = captor.getValue();
    assertNotNull(event.eventId());
    assertNotNull(event.timestamp());
    assertEquals("loadPortfolio", event.operationName());
    assertEquals("QUERY", event.operationType());
    assertTrue(event.mfaVerified());
    assertTrue(event.permissions().contains("READ_PORTFOLIO"));
  }

  @Test
  void emitsAnonymousEventWhenNoJwt() {
    WebGraphQlRequest request =
        makeRequest(
            "query { loadPortfolio(portfolioId: \"p1\") { id } }", "loadPortfolio", Map.of(), null);

    WebGraphQlInterceptor.Chain chain = mock(WebGraphQlInterceptor.Chain.class);
    when(chain.next(any())).thenReturn(Mono.just(mock(WebGraphQlResponse.class)));

    interceptor.intercept(request, chain).block();

    ArgumentCaptor<AuditEvent> captor = ArgumentCaptor.forClass(AuditEvent.class);
    verify(dispatcher).dispatch(captor.capture());

    AuditEvent event = captor.getValue();
    // raw userId is no longer stored; verify a non-null hash is present
    assertNotNull(event.userIdHash(), "userIdHash must be present even for anonymous requests");
    assertEquals(
        HashChainService.sha256Hex(TEST_SALT + "anonymous"),
        event.userIdHash(),
        "Anonymous userId must be hashed consistently");
    assertFalse(event.mfaVerified());
  }

  @Test
  void hashChainIsPopulatedOnEachEvent() {
    WebGraphQlRequest request =
        makeRequest(
            "query { loadPortfolio(portfolioId: \"p1\") { id } }",
            "loadPortfolio",
            Map.of("portfolioId", "p1"),
            bearerToken(List.of("READ_PORTFOLIO"), true));

    WebGraphQlInterceptor.Chain chain = mock(WebGraphQlInterceptor.Chain.class);
    when(chain.next(any())).thenReturn(Mono.just(mock(WebGraphQlResponse.class)));

    interceptor.intercept(request, chain).block();

    ArgumentCaptor<AuditEvent> captor = ArgumentCaptor.forClass(AuditEvent.class);
    verify(dispatcher).dispatch(captor.capture());

    AuditEvent event = captor.getValue();
    // first event in chain gets CHAIN_START as previousEventHash
    assertEquals(
        HashChainService.CHAIN_START,
        event.previousEventHash(),
        "First event in the chain must reference CHAIN_START");
  }

  @Test
  void masksPiiInArguments() {
    WebGraphQlRequest request =
        makeRequest(
            "query { readPersonalData(personId: \"123\") { id } }",
            "readPersonalData",
            Map.of("personId", "123", "firstName", "Jane", "email", "j@example.com"),
            bearerToken(List.of("READ_PII"), false));

    WebGraphQlInterceptor.Chain chain = mock(WebGraphQlInterceptor.Chain.class);
    when(chain.next(any())).thenReturn(Mono.just(mock(WebGraphQlResponse.class)));

    interceptor.intercept(request, chain).block();

    ArgumentCaptor<AuditEvent> captor = ArgumentCaptor.forClass(AuditEvent.class);
    verify(dispatcher).dispatch(captor.capture());

    Map<String, Object> args = captor.getValue().arguments();
    assertEquals(PiiMaskingService.REDACTED, args.get("firstName"));
    assertEquals(PiiMaskingService.REDACTED, args.get("email"));
    assertEquals("123", args.get("personId"));
  }

  @Test
  void classifiesMutationCorrectlyWhenDocumentStartsWithComment() {
    String documentWithComment =
        "# place an order\nmutation PlaceOrder($portfolioId: String!) {\n  placeOrder(portfolioId: $portfolioId, input: {isin: \"DE000\", side: BUY, numberOfShares: 1}) { orderId }\n}";
    WebGraphQlRequest request =
        makeRequest(
            documentWithComment,
            "PlaceOrder",
            Map.of("portfolioId", "p1"),
            bearerToken(List.of("FINANCE_ADMIN"), true));

    WebGraphQlInterceptor.Chain chain = mock(WebGraphQlInterceptor.Chain.class);
    when(chain.next(any())).thenReturn(Mono.just(mock(WebGraphQlResponse.class)));

    interceptor.intercept(request, chain).block();

    ArgumentCaptor<AuditEvent> captor = ArgumentCaptor.forClass(AuditEvent.class);
    verify(dispatcher).dispatch(captor.capture());

    assertEquals(
        "MUTATION",
        captor.getValue().operationType(),
        "Document starting with comment must be classified as MUTATION not QUERY");
  }

  @Test
  void defaultsOperationNameToAnonymousWhenAbsent() {
    WebGraphQlRequest request =
        makeRequest(
            "query { loadPortfolio(portfolioId: \"p1\") { id } }",
            null,
            Map.of("portfolioId", "p1"),
            bearerToken(List.of("READ_PORTFOLIO"), false));

    WebGraphQlInterceptor.Chain chain = mock(WebGraphQlInterceptor.Chain.class);
    when(chain.next(any())).thenReturn(Mono.just(mock(WebGraphQlResponse.class)));

    interceptor.intercept(request, chain).block();

    ArgumentCaptor<AuditEvent> captor = ArgumentCaptor.forClass(AuditEvent.class);
    verify(dispatcher).dispatch(captor.capture());

    assertEquals(
        "anonymous",
        captor.getValue().operationName(),
        "Null operationName must default to 'anonymous'");
  }

  // ---- helpers ----

  private String bearerToken(List<String> permissions, boolean mfa) {
    return "Bearer "
        + Jwts.builder()
            .subject("sub-test")
            .claim("uid", "user-test")
            .claim("sid", "session-test")
            .claim("permissions", permissions)
            .claim("mfa", mfa)
            .expiration(new Date(System.currentTimeMillis() + 60_000))
            .signWith(KEY)
            .compact();
  }

  private WebGraphQlRequest makeRequest(
      String document, String operationName, Map<String, Object> variables, String authHeader) {
    HttpHeaders headers = new HttpHeaders();
    if (authHeader != null) headers.set(HttpHeaders.AUTHORIZATION, authHeader);
    headers.set("X-Device-Id", "device-test");
    headers.set("X-Forwarded-For", "192.168.1.100");

    DefaultGraphQlRequest graphQlRequest =
        new DefaultGraphQlRequest(document, operationName, variables, Map.of());

    return new WebGraphQlRequest(
        URI.create("/graphql"),
        headers,
        null,
        null,
        Map.of(),
        graphQlRequest,
        "req-1",
        Locale.ENGLISH);
  }
}
