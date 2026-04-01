# Functional & Non-Functional Requirements

> Derived from BRD (`brd-mock.md`), `review_design.md`, and the reference implementation.
> Documented: 2026-03-31

---

## Functional Requirements (FR)

### FR1 — Capture Every GraphQL Request

Every inbound GraphQL operation (query, mutation, subscription) processed by the gateway
must produce exactly one audit event. No request may be silently skipped.

- **FR1-1** The audit event must include: `eventId`, `timestamp`, `userId`, `sessionId`,
  `ipAddress`, `deviceId`, `operationType`, `operationName`, `arguments` (masked),
  `permissions`, `mfaVerified`.
- **FR1-2** Anonymous operations (no `operationName`) must default to `"anonymous"` —
  null must never reach the event store.
- **FR1-3** Unauthenticated requests (missing/invalid JWT) must still produce an audit
  event with `userId = "anonymous"`, empty `permissions`, `mfaVerified = false`.

---

### FR2 — Permission Capture

- **FR2-1** Each audit event must carry the full set of permissions the user held **at the
  time of the request**, extracted from the JWT.
- **FR2-2** Permission extraction must happen once, in-process at the gateway, with no
  downstream network call.
- **FR2-3** The `mfaVerified` boolean must be extracted from the JWT and included on every
  event so SOC rules can enforce MFA on sensitive operations.

---

### FR3 — PII Protection

- **FR3-1** Known PII fields (`firstName`, `lastName`, `email`, `dateOfBirth`, `address`,
  `street`, `postalCode`, `phoneNumber`, `ssn`) must be redacted to `[REDACTED]` before
  the event leaves the application process.
- **FR3-2** Redaction must be recursive — nested PII fields (e.g. `address.street` inside
  a mutation variable map) must not escape masking.
- **FR3-3** *(Planned — R4-2)* Correlatable identifiers (e.g. `userId`) should use
  deterministic SHA-256 + salt hashing so events can be correlated without exposing raw
  identifiers in the audit store.

---

### FR4 — Immutable Storage

- **FR4-1** All audit events must be persisted to an immutable store. No event may be
  modified or deleted outside a break-glass compliance process.
- **FR4-2** Long-term archive must be queryable for forensic analysis (ad-hoc SQL via
  Athena against S3 Parquet).
- **FR4-3** *(Planned — R4-1)* Each event should include a hash of the previous event
  (hash chaining) to provide a cryptographic forensic integrity proof.

---

### FR5 — Real-Time SOC Alerting

- **FR5-1** The system must allow the SOC to define rules that match on any combination of
  `operationType`, `operationName`, `permissions`, and `mfaVerified`.
- **FR5-2** A matched rule must produce an alert to PagerDuty / Slack within **5 seconds**
  of the originating request.
- **FR5-3** Example mandatory rule: alert if `placeOrder` or `withdrawFunds` is called
  with `mfaVerified = false` or without `FINANCE_ADMIN` permission.
- **FR5-4** *(Planned — R5-1)* SOC alerting should use two layers: Lambda for real-time
  critical rules; OpenSearch Alerting for SOC-authored pattern detection.

---

### FR6 — Forensic Query

- **FR6-1** Compliance Officers must be able to run ad-hoc SQL queries over historical
  audit logs without impacting the live system.
- **FR6-2** The query layer must support filtering by `userId`, `operationName`,
  `timestamp` range, and `permissions`.

---

## Non-Functional Requirements (NFR)

### NFR1 — Throughput

| Metric | Requirement |
|--------|-------------|
| Sustained RPS | ≥ 1,160 RPS (100M requests/day) |
| Peak RPS | ≥ 6,000 RPS (3–5× burst) |
| Interceptor throughput (validated) | ≥ 10,000 RPS in-process (load test) |

The audit interceptor must not become the throughput bottleneck. Kinesis shard capacity
is the expected production ceiling.

---

### NFR2 — Latency

| Metric | Requirement |
|--------|-------------|
| Interceptor overhead (avg) | < 1 ms per request on the hot path |
| Interceptor overhead (p99) | *(Planned — R6-1)* to be measured and documented |
| SOC alert latency | < 5 seconds from event occurrence to PagerDuty |

The audit path must be **asynchronous and fire-and-forget**. The GraphQL response must
never be delayed waiting for audit I/O.

---

### NFR3 — Reliability / Durability

| Scenario | Requirement |
|----------|-------------|
| Normal operation | Zero event loss |
| Kinesis degraded (short, < 17s at peak) | Events buffered in in-memory queue (100k capacity) |
| Kinesis degraded (prolonged) | Events spilled to Chronicle Queue (disk); replayed on recovery |
| Kinesis PUTs fail after retries | Events written to dead-letter S3 for replay |
| JVM shutdown (SIGTERM) | `@PreDestroy` drain — up to 5s flush before exit |
| Queue overflow (extreme load) | Event dropped + `droppedCount` metric incremented + `log.warn` |

Delivery guarantee: **at-least-once** (Kinesis). Duplicate suppression is the
responsibility of downstream consumers (idempotent indexing via `eventId`).

---

### NFR4 — Security & Tamper-Evidence

| Control | Requirement |
|---------|-------------|
| JWT validation | HMAC-SHA256 signature verified in-process; tokens signed with a different key rejected |
| PII at rest | Raw PII never written to any external store; redacted before enqueue |
| Audit store immutability | S3 Object Lock (WORM), Compliance mode, 7-year retention |
| Encryption at rest | KMS Customer Managed Key (CMK) on Kinesis records and S3 objects |
| Access control | IAM deny policy blocks `s3:DeleteObject` for all roles except break-glass |
| Control-plane monitoring | AWS CloudTrail on all S3/Kinesis API calls; alerts on unauthorized tampering |
| Forensic integrity | *(Planned — R4-1)* Hash chaining on events |

---

### NFR5 — Compliance & Privacy (GDPR)

| Requirement | Design response |
|-------------|----------------|
| Data minimisation | Only audit-relevant fields captured; raw PII redacted at source |
| Right to erasure | *(Planned — R7-3)* Per-user DEK encryption; key deletion satisfies erasure without touching the log |
| Retention | 7-year minimum for financial audit (regulation); S3 Object Lock enforces this |
| Immutability vs. erasure tension | Known conflict — requires full DEK lifecycle design (next session) |

---

### NFR6 — Observability

| Signal | Implementation |
|--------|---------------|
| `droppedCount` | `AtomicLong` exposed via Micrometer gauge |
| `queueSize` | `ArrayBlockingQueue.size()` exposed via Micrometer gauge |
| `dispatchedCount` | `AtomicLong` exposed via Micrometer gauge |
| Audit events | Structured JSON logged at INFO via `[AUDIT]` prefix (stub for Kinesis) |
| SRE alerting | Micrometer gauges feed CloudWatch / Grafana dashboards; alert on `droppedCount > 0` |

---

### NFR7 — Cost

| Component | Estimate (100M events/day) |
|-----------|---------------------------|
| Kinesis Data Streams | ~$50/month (standard mode, 1 shard) |
| S3 (Parquet archive) | ~$5–20/month (Intelligent-Tiering) |
| Kinesis Data Firehose | ~$15/month |
| AWS Lambda (indexer) | ~$5/month |
| Amazon OpenSearch | ~$100–150/month (3-node, 30-day hot window) |
| Athena (forensic queries) | Pay-per-query; ~$5/month for low-frequency compliance use |
| **Total estimate** | **~$180–240/month** |

OpenSearch dominates cost. For cost reduction: reduce hot-window retention or use
OpenSearch Serverless.

---

### NFR8 — Schema Evolution

*(Planned — R7-1)* `AuditEvent` schema changes must not break existing consumers.
Strategy to be designed: versioned event envelope, Glue Schema Registry, or
backward-compatible field additions only.

---

### NFR9 — Multi-Region

*(Planned — R7-2)* If expanding beyond EU, replication strategy for Kinesis stream and
S3 archive must be designed (S3 Cross-Region Replication, Kinesis cross-region, or
active-passive standby).

---

## Assumptions

### A1 — JWT Pre-Validation
The upstream AWS ALB / API Gateway validates the JWT signature before forwarding the
request to the ECS container. The `JwtPermissionExtractor` performs defence-in-depth
re-verification only. This means:
- No latency is added for primary JWT validation on the hot path.
- If the upstream validator is misconfigured, the interceptor is the last line of defence.

### A2 — Permissions Are Claim-Embedded
User permissions are embedded in the JWT at token-issue time by the Identity Provider.
They are **not** fetched from an external RBAC service on the request hot path.
- Implication: permissions in the audit event reflect what the token stated, not what a
  live RBAC system would return. Stale permissions (token not yet revoked) are a known
  limitation.

### A3 — Volume Profile
- 100M requests/day = ~1,160 RPS sustained average.
- Peak burst estimated at 3–5× = ~3,500–6,000 RPS.
- Queue capacity of 100k events absorbs ~17 seconds of peak burst if drain stalls.

### A4 — Single Region (EU)
The current design targets a single AWS region (EU). Multi-region is a future concern
(NFR9 / R7-2) and is not addressed in this reference implementation.

### A5 — GDPR Retention vs. Erasure
7-year financial audit retention is legally required. GDPR right-to-erasure applies to
personal data within the audit log. The assumption is that **DEK-based erasure** (deleting
the encryption key, not the record) satisfies GDPR erasure obligations for this use case.
This assumption requires legal sign-off and is not yet fully designed (R7-3).

### A6 — Kinesis as the Canonical Sink
The reference implementation stubs the Kinesis write with a `log.info` statement. All
throughput and latency numbers in `PERFORMANCE.md` reflect the **in-process hot path only**
(queue enqueue), not end-to-end pipeline latency including Kinesis I/O.

### A7 — Single Interceptor Per Gateway Instance
One `GraphQlAuditInterceptor` instance runs per JVM. There is no cross-instance
deduplication. If the gateway scales horizontally, each instance emits its own events
independently — Kinesis `eventId` (UUID) is the deduplication key for downstream consumers.

### A8 — Schema-Level PII Classification Is Static
PII fields are defined as a hardcoded `Set<String>` in `PiiMaskingService`. The assumption
is that the GraphQL schema is stable and PII fields are known at build time. Dynamic
schema-driven annotation (e.g. `@pii` directive) is a future enhancement.

### A9 — Operation Type Resolution
The graphql-java `Parser` is used to resolve operation type. The assumption is that all
inbound documents are syntactically valid GraphQL. Malformed documents return `"UNKNOWN"`
as the operation type — they are still audited, not dropped.
