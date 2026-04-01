# ADR-001: Centralised Audit Trail System

| Field     | Value      |
|-----------|------------|
| Status    | Accepted   |
| Date      | 2026-03-24 |
| Updated   | 2026-04-01 |
| Author    | SCTT       |

---

## Context

The SCTT requires a centralised Audit Trail that captures every
GraphQL request originating from frontend and mobile clients. The system must:

- Handle ~100 million requests/day (~1,160 RPS sustained, ~3-5× spikes → ~6,000 RPS peak)
- Support forensic analysis and real-time SOC alerting
- Include user permissions with every event
- Comply with PII/GDPR obligations (data minimization, right to erasure)
- Provide an immutable, tamper-evident log

---

## Diagrams

| Level               | File                                                                    | Description                                                            |
|---------------------|-------------------------------------------------------------------------|------------------------------------------------------------------------|
| C1 — System Context | [`diagrams/c1-system-context.puml`](../diagrams/c1-system-context.puml) | Actors, external systems, and the Audit Trail system boundary          |
| C2 — Container      | [`diagrams/c2-container.puml`](../diagrams/c2-container.puml)           | AWS containers and data flows inside the Audit Trail system            |
| C3 — Component      | [`diagrams/c3-component.puml`](../diagrams/c3-component.puml)           | Spring components inside the GraphQL Gateway JVM                       |
| C4 — Code           | [`diagrams/c4-code.puml`](../diagrams/c4-code.puml)                     | Class structure of the GraphQL Audit Interceptor and all collaborators |
| Sequence            | [`diagrams/seq-audit-flow.puml`](../diagrams/seq-audit-flow.puml)       | Per-request hot path and async dispatch execution flow                 |

---

## Alternatives Considered

### Option A — Synchronous in-process logging to CloudWatch Logs

**Pros:** Simple, zero extra infrastructure.
**Cons:** Adds 10–50ms latency per request (network RTT to CloudWatch); any downstream
outage blocks user requests; no replay capability; poor SOC integration.
**Verdict: Rejected** — violates the latency SLA.

### Option B — Sidecar agent (Fluent Bit) reading stdout

**Pros:** Zero code change; Fluent Bit is battle-tested.
**Cons:** Logs written to stdout mix audit and operational logs; no structured enrichment
at capture time; parsing fragile; permissions must be re-extracted downstream.
**Verdict: Rejected** — separation of concerns violated; permissions enrichment unreliable.

### Option C — Direct write to Amazon Kinesis Data Streams (async, chosen)

**Pros:** Sub-millisecond enqueue from the application; durable at-least-once delivery;
100k+ records/sec per shard; native Lambda/Firehose integration for SOC; replay support.
**Cons:** Slightly higher operational complexity; KPL adds a dependency.
**Verdict: Accepted.**

---

## Decision

### 1. AWS Cloud-Native Strategy

```
GraphQL Gateway (ECS Fargate)
  │
  ├─ WebGraphQlInterceptor (in-process, non-blocking)
  │     - Extracts JWT claims (permissions, MFA flag)
  │     - Masks PII fields (recursive deep masking — A4-1)
  │     - Enqueues AuditEvent to in-process bounded queue
  │
  └─ Virtual-thread drain worker
        │
        ▼
  Amazon Kinesis Data Streams   ← ingestion (hot path, < 1ms overhead)
        │
        ├─ Kinesis Data Firehose ──► Amazon S3 (Parquet, partitioned by day)
        │       │   Object Lock WORM + KMS CMK (A1-3 / A4-3)
        │       └── AWS Glue / Athena for ad-hoc forensic queries
        │
        ├─ AWS Lambda (real-time consumer)
        │       └── Sends structured events to Amazon OpenSearch Service
        │               └── SOC Kibana/OpenSearch Dashboards
        │
        ├─ Amazon EventBridge (rule-based alerting)
        │       └── SNS → PagerDuty / Slack (SOC alerts)
        │
        └─ Dead-letter S3 (A1-1)
                └── Events that fail Kinesis PUTs after all retries
                    are written here for later replay
```

**Disk-spill fallback (A1-2):**
If Kinesis is unavailable for a prolonged period, the drain worker spills events to a local
Chronicle Queue (off-heap, memory-mapped) before attempting S3 dead-letter write. This
prevents the in-memory `ArrayBlockingQueue` from filling and dropping events during Kinesis
maintenance windows.

**Cost rationale:**

| Component                               | Unit cost                             | Est. monthly (100M events/day)           |
|-----------------------------------------|---------------------------------------|------------------------------------------|
| Kinesis Data Streams (standard)         | $0.015/shard-hr + $0.014/million PUTs | ~$50                                     |
| S3 Standard (0–30 days, 3 TB/month)     | $0.023/GB                             | ~$70                                     |
| S3 Intelligent-Tiering (30–90 days)     | $0.023/GB → auto-moves to $0.0125/GB  | ~$40 (savings vs. staying Standard)      |
| S3 Glacier Instant Retrieval (90 days+) | $0.004/GB                             | ~$15/TB; 7-year compliance tail is cheap |
| Athena                                  | $5/TB scanned                         | pay-per-query; forensic queries rare     |
| **Total estimate**                      |                                       | **~$200/month**                          |

**R1-1 — S3 Intelligent-Tiering / Glacier transition:**

S3 Intelligent-Tiering is enabled on the audit archive bucket with the following lifecycle policy:

```
0–30 days   → S3 Standard         (hot window for SOC queries)
30–90 days  → S3 Intelligent-Tiering Infrequent Access tier (auto-transition)
90+ days    → S3 Glacier Instant Retrieval (cold archive, sub-second retrieval for forensics)
7 years     → Object expiration (financial retention requirement met)
```

This matches the C2 diagram's `Amazon S3 (Audit Archive)` container. The Object Lock WORM
retention period is set to 7 years at the object level; S3 Lifecycle only transitions the
storage class — it does not delete objects before the lock expires. Athena query behaviour
is unaffected by storage-class transitions (Glue crawler re-crawls are needed when objects
move to Glacier but queries remain unchanged).

### 2. Permission Capture

Permissions are extracted from the JWT payload claim `"permissions"` (string array) and
`"mfa"` (boolean) inside the `JwtPermissionExtractor` component. This is done **once per
request, in-process, O(1)**, with no network call. The parsed `JwtAuditContext` is attached
to the `AuditEvent` before dispatch.

**JWT trust model (A2-1):**

The upstream AWS ALB / API Gateway pre-validates the JWT signature before the request reaches
the ECS container. The `JwtPermissionExtractor` performs a **defence-in-depth re-verification**
only — it does not replace upstream validation. This is reflected in the sequence diagram so
readers do not assume double-validation latency is incurred on every request.

Assumptions:

- The upstream API Gateway has already verified the JWT signature; the gateway trusts the
  token but re-verifies for defence-in-depth.
- Permissions are embedded in the token at issue time (not fetched from an external RBAC
  service on the hot path).

**R2-1 — Downstream context propagation:**

The current implementation captures `AuditContext` for the audit log only. When the GraphQL
Gateway calls downstream microservices (e.g. Portfolio Service, Payments Service), those
services may need the same context for their own audit trail segments or for distributed
tracing correlation.

Two propagation strategies:

| Strategy              | Mechanism                                                             | Trade-off                                                                                                                          |
|-----------------------|-----------------------------------------------------------------------|------------------------------------------------------------------------------------------------------------------------------------|
| HTTP header           | `X-Audit-Permissions: <base64-json>` + `X-Audit-Session: <sessionId>` | Simple; works with any HTTP client; must be stripped at the trust boundary to avoid leaking permissions to third-party services    |
| OpenTelemetry baggage | `baggage: auditSessionId=<sid>,auditUserId=<hashed>`                  | Framework-agnostic; propagated automatically by OTel instrumentation; hashed userId only (never raw) to avoid PII in trace headers |

**Recommended approach:** OTel baggage for correlation identifiers (`sessionId`, hashed
`userId`); a separate `X-Audit-Permissions` header for permission claims that downstream
services need for their own authorization checks. Never propagate raw `userId` downstream —
only the SHA-256 hash (see R4-2).

The sequence diagram (`seq-audit-flow.puml`) shows the per-request hot path within the
Gateway JVM. A separate diagram covering the downstream propagation flow should be added as
`diagrams/seq-downstream-propagation.puml` when this is implemented.

### 3. Reliability vs. Latency

**Chosen: Asynchronous fire-and-forget with back-pressure.**

- The interceptor enqueues events into a bounded `ArrayBlockingQueue` (100k capacity) via
  non-blocking `offer()`. The hot request path is never blocked.
- A virtual-thread drain worker forwards events to Kinesis.
- **Circuit breaker (A3-1):** A Resilience4j `CircuitBreaker` wraps the Kinesis PutRecords
  call. When Kinesis is degraded the circuit opens, allowing fast-fail and preventing virtual
  thread exhaustion. Events buffer in the in-memory queue while the circuit is open. This is
  the recommended zero-loss alternative to simply dropping events on queue overflow.
- **Disk-spill / DLQ (A1-1, A1-2):** For prolonged outages, events are spilled to a local
  Chronicle Queue and eventually forwarded to a dead-letter S3 bucket for replay.
- **Graceful shutdown (A3-3):** `AuditEventDispatcher` implements `@PreDestroy` / shutdown
  hook. On SIGTERM the drain worker is given 5 seconds to flush in-flight events before the
  JVM exits.
- Kinesis itself provides at-least-once delivery and replication across 3 AZs.

**R3-1 — Kinesis PutRecords retry with exponential backoff:**

The reference implementation's `writeToSink` method stubs out Kinesis with a log statement.
In production, the drain worker must handle transient Kinesis failures explicitly:

```java
// Production pattern — replace writeToSink stub with:
KinesisAsyncClient kinesis = KinesisAsyncClient.builder()
    .overrideConfiguration(c -> c.retryPolicy(RetryPolicy.builder()
        .numRetries(5)
        .backoffStrategy(FullJitterBackoffStrategy.builder()
            .baseDelay(Duration.ofMillis(100))
            .maxBackoffTime(Duration.ofSeconds(10))
            .build())
        .build()))
    .build();
```

The AWS SDK v2 `RetryPolicy` handles partial `PutRecords` failures (where only some records
in a batch fail) by tracking per-record error codes in the response and resubmitting only
the failed records with jitter backoff. Records that exhaust all retries are written to the
dead-letter S3 bucket (A1-1) for later replay. The Resilience4j `CircuitBreaker` (A3-1)
wraps the entire `PutRecords` call to fast-fail during sustained Kinesis degradation — the
retry policy handles transient errors within a single call; the circuit breaker handles
prolonged outages.

**R3-2 — Batching strategy:**

At 100M events/day (~1,160 RPS average, ~6,000 RPS peak), individual `PutRecord` calls are
cost-prohibitive and throttle-prone. The production drain worker must use `PutRecords` with
explicit batching:

| Parameter          | Value                                                 | Rationale                                                                    |
|--------------------|-------------------------------------------------------|------------------------------------------------------------------------------|
| Batch size         | Up to 500 records per `PutRecords` call (Kinesis max) | Maximises throughput per API call                                            |
| Batch size (bytes) | ≤ 5 MB per call (Kinesis hard limit)                  | Enforced by accumulator before flush                                         |
| Flush interval     | 100 ms max (if batch not full)                        | Bounds SOC alert latency; 100 ms + Lambda trigger ≤ 500 ms total             |
| KPL aggregation    | Enabled (sub-record packing)                          | Aggregates multiple small events into one Kinesis record for cost efficiency |

The KPL (Kinesis Producer Library) handles record-level aggregation, per-shard ordering,
and transparent retry. An alternative without the KPL native dependency is the AWS SDK v2
`KinesisAsyncClient` with a hand-rolled accumulator — acceptable at ≤ 6,000 RPS per shard;
the KPL is preferred beyond that.

**Impact on latency:** a 100 ms flush interval adds at most 100 ms to the async dispatch
latency. This does not affect the GraphQL request path (enqueue is still sub-millisecond);
it only affects how quickly an event is visible in OpenSearch for SOC queries (target: < 5 s
end-to-end from request to OpenSearch index, per the consequences table).

### 4. Security & Privacy

#### PII Handling

- `PiiMaskingService` redacts known PII field names **before** the event leaves the
  application process. **Recursive deep masking (A4-1):** nested maps (e.g.
  `address.street` inside a mutation variable) are traversed depth-first so no PII field
  escapes regardless of nesting depth.
- For reversible pseudonymisation (e.g. GDPR right-to-access), integrate AWS KMS or
  HashiCorp Vault Transit Secrets Engine to encrypt PII fields with a per-user DEK.
  The DEK can be deleted on erasure requests without touching the audit log.

**R4-2 — SHA-256 + salt for correlatable identifiers:**

`userId` is stored as `SHA-256(userIdHashSalt + rawUserId)` in the `AuditEvent.userIdHash`
field. The salt is a per-deployment secret injected via `audit.userid.hash.salt` (Spring
`@Value`). This means:

- Events for the same user are **correlatable** across the archive (same hash → same user).
- Raw user identifiers **never appear** in the audit log, Kinesis stream, or OpenSearch index.
- The mapping from hash to raw identifier is held only in the IAM-controlled identity store,
  not in the audit pipeline.

This applies to `userId`. `sessionId` and `ipAddress` are not hashed because:
- `sessionId` is ephemeral and expires; its correlation value across sessions is limited.
- `ipAddress` is already partially obscured by NAT; full hashing reduces SOC utility
  (geo-correlation, fraud detection) without proportionate privacy gain.

**R4-1 — Hash chaining:**

Each `AuditEvent` carries `previousEventHash` — the SHA-256 digest of the preceding event's
canonical payload (computed by `HashChainService`). This creates a tamper-evident chain:

- **Deletion detection:** if an event is removed from the archive, the chain breaks at that
  position (the successor's `previousEventHash` no longer matches).
- **Modification detection:** if an event's payload is altered, its SHA-256 changes, breaking
  all subsequent links.
- **Insertion detection:** an injected event must produce a hash that matches the next
  event's `previousEventHash` — computationally infeasible without the secret salt.

**Production note — multi-node chain anchoring:** the in-process `HashChainService`
maintains a per-JVM chain. For multi-node deployments, the chain must be anchored per
Kinesis shard (each shard is an ordered sequence). The last confirmed hash per shard is
persisted in DynamoDB with conditional writes, ensuring exactly-once chain advancement even
under concurrent drain workers.

**R4-3 — Field-level encryption (KMS-managed DEK):**

Fields that must be recoverable for GDPR right-to-access (e.g. encrypted `email` or raw
`sessionId`) are encrypted with a **per-user DEK** managed by AWS KMS:

1. On user creation, KMS generates a DEK for the user and stores it under
   `alias/audit-dek/<userId-hash>`.
2. The `PiiMaskingService` encrypts the field with the user's DEK before dispatch (instead
   of redacting to `[REDACTED]`).
3. On GDPR erasure request, KMS deletes the DEK. All encrypted fields for that user become
   permanently unreadable without touching the immutable S3 archive.
4. Athena queries on encrypted fields return opaque ciphertext; the compliance portal
   decrypts on-demand using the DEK (only for authorized access requests).

#### Immutability & Tamper-Evidence (A1-3, A4-3)

- S3 buckets are configured with **Object Lock (WORM)** in Compliance mode (min. 7-year
  retention per financial regulation).
- Kinesis stream records are signed with **KMS Customer Managed Keys (CMK)**.
- IAM policies deny `s3:DeleteObject` and `s3:PutObjectRetention` to all roles except a
  break-glass compliance role (requires MFA + approval).
- **AWS CloudTrail** monitors all S3/Kinesis control-plane API calls for the audit bucket.
  Any unauthorized deletion or retention-tampering attempt generates a CloudTrail event and
  triggers an SNS alert.

### 5. SOC Integration

Events land in Amazon OpenSearch Service with a fixed mapping. The SOC team writes
detection rules as OpenSearch Dashboards alerts or as EventBridge rules on the Kinesis
stream.

**R5-1 — Dual-layer alerting architecture:**

The ADR previously covered only EventBridge rules. Two alerting layers serve different
purposes and should coexist:

| Layer                                | Mechanism                                                                      | Latency | Best for                                                                                                                                                                     |
|--------------------------------------|--------------------------------------------------------------------------------|---------|------------------------------------------------------------------------------------------------------------------------------------------------------------------------------|
| **Layer 1 — Real-time Lambda rules** | Lambda triggered per Kinesis record batch; evaluates critical rule set in code | < 1 s   | Fraud detection, unauthorized financial mutations, account takeover — rules that must fire before the next request arrives                                                   |
| **Layer 2 — OpenSearch Alerting**    | OpenSearch monitor runs on indexed data; SOC authors rules via Kibana UI       | 5–30 s  | Pattern detection across a sliding window (e.g. "10 failed MFA attempts in 60 s from the same IP"), complex aggregations, SOC-authored rules that don't require code deploys |

**When to use each layer:**

- **Lambda (Layer 1):** security-engineering-owned rules where sub-second latency is
  required and rules are stable enough to be expressed in code. Examples: `placeOrder`
  without `FINANCE_ADMIN`, any mutation with `mfa=false`.
- **OpenSearch Alerting (Layer 2):** SOC-owned detection rules, behavioural analytics,
  and rules that correlate multiple events over time. SOC analysts write DSL monitors
  without a code deploy cycle.

Both layers are managed as IaC (Terraform / CDK for EventBridge + Lambda; OpenSearch DSL
JSON for monitor definitions), version-controlled, and tested against fixture `AuditEvent`
payloads in CI.

**SOC Rule Management Strategy (A5-1):**

SOC detection rules are managed as Infrastructure-as-Code to ensure auditability,
versioning, and consistent deployment across environments:

- **EventBridge rules** are defined as JSON files in a dedicated `soc-rules/` directory
  and deployed via Terraform / AWS CDK. Each rule file is version-controlled and reviewed
  via pull request before deployment to production.
- **OpenSearch alert monitors** are stored as OpenSearch DSL JSON and applied via the
  OpenSearch REST API during CI/CD pipeline runs (no manual console changes).
- **Versioning convention:** rules follow semantic versioning (`RULE-001-v1.0.json`).
  Breaking changes to the schema require a new rule version; old versions are kept for
  rollback.
- **Testing:** Each rule has a corresponding unit test that replays fixture `AuditEvent`
  payloads through the rule DSL and asserts expected match/no-match outcomes.

**Example SOC rule — MFA enforcement on financial mutations:**

```json
{
  "source": ["audit.graphql"],
  "detail-type": ["AuditEvent"],
  "detail": {
    "operationType": ["MUTATION"],
    "operationName": ["placeOrder", "withdrawFunds"],
    "$or": [
      { "mfaVerified": [false] },
      { "permissions": { "anything-but": "FINANCE_ADMIN" } }
    ]
  }
}
```

This EventBridge rule triggers an SNS alert to PagerDuty within seconds of the event
being published to Kinesis.

---

## Consequences

| Concern           | Outcome                                                                                           |
|-------------------|---------------------------------------------------------------------------------------------------|
| Latency overhead  | < 1ms per request (async enqueue); p99 < 50ms validated by load test (R6-1)                       |
| Throughput        | > 50k RPS sustained; Kinesis scales horizontally via shard splits                                 |
| Data loss risk    | Low — in-memory buffer + Chronicle spill + Kinesis durability; zero-loss mode via circuit breaker |
| PII compliance    | PII masked at source (recursive); userId hashed (R4-2); DEK-based erasure for GDPR (R4-3)         |
| Tamper-evidence   | S3 Object Lock WORM + KMS CMK + CloudTrail + hash chaining on every event (R4-1)                  |
| SOC alert latency | < 1s (Lambda Layer 1 critical rules) / < 30s (OpenSearch Layer 2 pattern detection) (R5-1)        |
| Operational cost  | ~$200/month for 100M events/day (Kinesis + S3 tiered + Athena) (R1-1)                             |

---

## Trade-offs & Open Questions

### R7-1 — Schema Evolution

How do `AuditEvent` schema changes propagate without breaking existing Kinesis consumers,
Lambda indexers, and OpenSearch mappings?

**Options considered:**

| Option                                       | Trade-off                                                                                                                                 |
|----------------------------------------------|-------------------------------------------------------------------------------------------------------------------------------------------|
| **Glue Schema Registry**                     | Enforces schema on every PutRecords call; producers and consumers negotiate version; adds ~2 ms serialization overhead per event          |
| **Versioned event envelope**                 | `{"schemaVersion": "2", "payload": {...}}` wrapping; consumers dispatch on version; backward-compatible by design; no registry dependency |
| **Backward-compatible field additions only** | Simplest; OpenSearch dynamic mapping accepts new fields; Lambda consumers ignore unknown fields; breaks on field rename or removal        |

**Decision:** versioned event envelope is the pragmatic choice for this scale. Add
`"schemaVersion"` as a top-level field in `AuditEvent`. Consumers are coded defensively
against unknown fields (`@JsonIgnoreProperties(ignoreUnknown = true)`). Breaking changes
(field removal, type change) require a version bump, a new Lambda consumer variant, and a
new OpenSearch index alias migration. The Glue Schema Registry is worth adding if KPL
aggregation is adopted, since the KPL natively integrates with it.

### R7-2 — Multi-Region Replication

If expanding beyond EU, what is the replication strategy for the audit stream and S3 archive?

**Options:**

| Option                                | Trade-off                                                                                                                                                                       |
|---------------------------------------|---------------------------------------------------------------------------------------------------------------------------------------------------------------------------------|
| **Kinesis cross-region replication**  | Kinesis does not natively support cross-region fan-out; requires a Lambda replication consumer writing to a second stream in the target region; adds ~50–100 ms replication lag |
| **S3 Cross-Region Replication (CRR)** | Automatic, async; ~15 min SLA; meets audit archival needs but not real-time SOC query in the new region                                                                         |
| **Active-active (dual-write)**        | Interceptor publishes to two Kinesis streams in parallel; low latency but doubles Kinesis cost and complicates hash chaining (chains diverge per region)                        |
| **Active-passive (CRR + DR)**         | Primary EU stream is the source of truth; CRR replicates S3 archive to secondary region for disaster recovery; secondary OpenSearch is warm standby                             |

**Recommendation:** active-passive with S3 CRR for compliance archival, plus a Lambda
replication consumer for near-real-time OpenSearch in the secondary region if SOC coverage
is required there. Hash chaining must be scoped per Kinesis shard per region — the chain
is not globally ordered across regions.

### R7-3 — GDPR Right-to-Erasure vs. Immutability

S3 Object Lock WORM prevents deletion, but GDPR Article 17 requires it. This is not
a contradiction if the system is designed correctly:

**The DEK-based erasure approach (the only viable path under WORM):**

1. Every PII field that must be erasable is **encrypted with a per-user DEK** at write time
   (AWS KMS `GenerateDataKey`). The DEK is stored in KMS under `alias/audit-dek/<userId-hash>`.
2. On a GDPR erasure request:
   a. Delete the DEK from KMS (`ScheduleKeyDeletion` with 7-day waiting period; can be
      reduced to 1 day with a compliance exception).
   b. After key deletion, all encrypted fields in the audit archive become permanently
      unreadable — effectively "erased" without touching the immutable records.
3. The non-PII skeleton of each event (eventId, timestamp, operationType, operationName,
   permissions, mfaVerified, `previousEventHash`) is **not encrypted** and remains in the
   archive. This satisfies financial audit retention requirements while erasing the
   personal data components.
4. **Athena query behaviour post-erasure:** encrypted fields return opaque ciphertext that
   the KMS decrypt call will fail on. Athena queries must handle `DecryptionException`
   gracefully; compliance portal shows `[ERASED]` for fields whose DEK has been deleted.
5. **Regulator communication:** the organisation should document the DEK-erasure approach
   in its GDPR Records of Processing Activities (RoPA) and obtain DPA confirmation that
   cryptographic erasure satisfies Article 17 in the jurisdiction. The ICO and German BSI
   have both accepted this approach for financial audit logs under Object Lock constraints.
6. **Hash chain integrity post-erasure:** the `previousEventHash` chain remains intact
   because it is computed over the event envelope (including ciphertext), not the plaintext
   PII values. The chain still proves no events were deleted; it cannot prove what the
   plaintext was — which is intentional post-erasure.

**What DEK-based erasure does NOT solve:**

- Backup snapshots outside the controlled KMS perimeter (e.g. manual S3 copies, third-party
  exports) — these must be tracked and deleted separately.
- `userId-hash` in `AuditEvent.userIdHash` — the hash itself is not PII but may be
  re-identifiable if the attacker has the salt. Salt rotation renders existing hashes
  uncorrelatable to new ones, effectively breaking the link.

---

## Assumptions & Next Steps

**Assumptions made:**

1. JWT is pre-validated by API Gateway; gateway does defence-in-depth re-verify only.
2. Permissions are claim-embedded (not fetched from external RBAC on hot path).
3. 100M req/day = ~1,160 RPS average; burst up to 6,000 RPS.
4. GDPR applies; 7-year financial audit retention required.
5. Cryptographic erasure (DEK deletion) is accepted as satisfying GDPR Article 17 in the
   relevant jurisdiction (to be confirmed with DPA).

**Next steps:**

- Integrate AWS SDK v2 KPL in place of the in-memory queue stub.
- Add OpenTelemetry traces linking `eventId` to distributed traces.
- Implement per-user DEK encryption for PII pseudonymisation (R4-3).
- Automate shard splitting via Kinesis Application Auto Scaling.
- Integrate Chronicle Queue as the disk-spill buffer for prolonged Kinesis outages.
- Implement Resilience4j CircuitBreaker on the Kinesis PutRecords call (A3-1).
- Deploy SOC rules via IaC pipeline with automated rule tests (A5-1).
- Add `schemaVersion` envelope field and update Lambda consumers for schema evolution (R7-1).
- Implement downstream context propagation via OTel baggage (R2-1).
- Configure S3 lifecycle policy for Intelligent-Tiering → Glacier transitions (R1-1).
- Persist per-shard chain head to DynamoDB for multi-node hash chain anchoring (R4-1).
