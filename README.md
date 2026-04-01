# Centralised GraphQL Audit Trail — Reference Implementation

A production-quality reference implementation of a centralised audit trail system for a
GraphQL Gateway, built with Java 21 and Spring Boot 4.

## Architecture Overview

Every inbound GraphQL request is intercepted by `GraphQlAuditInterceptor`, which:

1. Extracts JWT claims (userId, sessionId, permissions, MFA status) — in-process, no network call
2. Masks PII fields recursively (`firstName`, `lastName`, `email`, `address`, etc.)
3. Hashes `userId` with SHA-256 + salt — correlatable, never reversible
4. Constructs an `AuditEvent` with a hash-chain link to the previous event
5. Enqueues it non-blocking to an `ArrayBlockingQueue` (100k capacity)
6. A virtual-thread drain worker forwards events to Kinesis (stubbed as `log.info` here)

---

## Prerequisites

| Requirement | Version |
|-------------|---------|
| Java | 21+ |
| Maven | 3.9+ |

---

## Running the Application

```bash
# Clone and build
mvn clean package -DskipTests

# Run
mvn spring-boot:run
```

The server starts on `http://localhost:8080`.

### Environment Variables

| Variable | Default | Description |
|----------|---------|-------------|
| `AUDIT_JWT_SECRET` | `changeme-this-is-32-char-secret!!` | HMAC-SHA256 signing key (32+ chars). Override in production. |

```bash
# Run with a custom secret
AUDIT_JWT_SECRET=my-production-secret-key-here!! mvn spring-boot:run
```

---

## Running the Tests

```bash
# Run all tests
mvn test

# Run a specific test class
mvn test -Dtest=GraphQlAuditInterceptorTest
mvn test -Dtest=PiiMaskingServiceTest
mvn test -Dtest=JwtPermissionExtractorTest
mvn test -Dtest=AuditInterceptorLoadTest
```

### What each test validates

| Test Class | What it covers |
|------------|----------------|
| `GraphQlAuditInterceptorTest` | Full interceptor flow: JWT extraction, PII masking, hash chaining, anonymous events, operation type classification, null operation name |
| `PiiMaskingServiceTest` | Shallow and deep recursive PII masking, non-PII fields preserved, nested address object |
| `JwtPermissionExtractorTest` | Valid token parsing, expired tokens, tampered signatures, tokens signed with a different key, missing MFA claim |
| `AuditInterceptorLoadTest` | 50,000 concurrent requests via Java 21 virtual threads — throughput ≥ 9k RPS, p99 latency < 100ms, zero drops |

---

## Exploring the API

GraphiQL (browser-based GraphQL IDE) is available at:

```
http://localhost:8080/graphiql
```

### Example: Load a Portfolio

```graphql
query {
  loadPortfolio(portfolioId: "portfolio-123") {
    id
    name
    baseCurrency
    positions {
      isin
      numberOfShares
    }
  }
}
```

### Example: Place an Order (Mutation)

```graphql
mutation PlaceOrder($portfolioId: String!) {
  placeOrder(
    portfolioId: $portfolioId,
    input: { isin: "DE0005140008", side: BUY, numberOfShares: 10 }
  ) {
    orderId
    status
  }
}
```

Variables:
```json
{ "portfolioId": "portfolio-123" }
```

### Example: Read Personal Data (PII masking demo)

```graphql
query {
  readPersonalData(personId: "p-123") {
    id
    firstName
    lastName
    email
    address {
      street
      city
    }
  }
}
```

---

## Validating the Audit Trail

Every request produces an `[AUDIT]` log line on stdout. Look for output like:

```
[AUDIT] {
  "eventId": "a3f1...",
  "timestamp": "2026-04-01T10:00:00Z",
  "userIdHash": "af20e7...",
  "sessionId": "session-xyz",
  "ipAddress": "127.0.0.1",
  "deviceId": "unknown",
  "operationType": "QUERY",
  "operationName": "loadPortfolio",
  "arguments": { "portfolioId": "portfolio-123" },
  "permissions": [],
  "mfaVerified": false,
  "jwtSubject": "anonymous",
  "previousEventHash": "CHAIN_START"
}
```

### What to verify

| Field | Expected behaviour |
|-------|--------------------|
| `userIdHash` | SHA-256 hash — never the raw userId |
| `previousEventHash` | `CHAIN_START` for the first event; SHA-256 of the previous event payload thereafter |
| `arguments` | PII fields (`firstName`, `email`, etc.) replaced with `[REDACTED]` |
| `operationType` | `QUERY` or `MUTATION` — correctly classified even when the document starts with a comment |
| `operationName` | Defaults to `"anonymous"` when the operation has no name |
| `mfaVerified` | `false` when no JWT is present |

---

## Project Structure

```
src/
├── main/java/org/example/
│   ├── AuditApplication.java               # Spring Boot entry point
│   ├── graphql/
│   │   ├── PersonalDataController.java     # readPersonalData query
│   │   ├── PortfolioController.java        # loadPortfolio query + placeOrder mutation
│   │   └── model/                          # GraphQL response types
│   └── scp/audit/
│       ├── AuditEvent.java                 # Immutable event record (userIdHash + previousEventHash)
│       ├── AuditEventDispatcher.java       # Bounded queue + virtual-thread drain worker + @PreDestroy
│       ├── GraphQlAuditInterceptor.java    # WebGraphQlInterceptor — main hot path
│       ├── HashChainService.java           # SHA-256 hash chaining
│       ├── JwtAuditContext.java            # Extracted JWT claims
│       ├── JwtPermissionExtractor.java     # JWT parsing and verification
│       └── PiiMaskingService.java          # Recursive PII field masking
├── main/resources/
│   ├── application.properties
│   └── graphql/schema.graphqls
└── test/java/org/example/scp/audit/
    ├── AuditInterceptorLoadTest.java
    ├── GraphQlAuditInterceptorTest.java
    ├── JwtPermissionExtractorTest.java
    └── PiiMaskingServiceTest.java
```

---

## Architecture Documentation

Detailed architecture decision records and diagrams are in `brainstorming/audit-logger/updated/`:

| Document | Description |
|----------|-------------|
| `adr/ADR-001-audit-trail-architecture.md` | Full architecture decision record — design choices, trade-offs, security, cost |
| `REQUIREMENTS.md` | Functional and non-functional requirements |
| `SOLUTION-ANALYSIS.md` | Options explored for each architectural decision with cost comparison |
| `PERFORMANCE.md` | Load test results and architectural implications |
| `diagrams/` | C1–C4 PlantUML diagrams + sequence diagram |
