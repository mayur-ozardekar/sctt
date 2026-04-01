# Solution Analysis — Options Explored

> Deep-dive into every major architectural decision: options considered, trade-offs,
> cost impact, and the chosen approach. Each option links to official documentation.
> Documented: 2026-03-31

---

## 1. Audit Event Ingestion — Streaming Layer

### Problem
We need to accept ~1,160 RPS sustained (~6,000 RPS peak) of audit events from the
GraphQL Gateway and fan them out to multiple consumers (archival, indexing, alerting)
without blocking the request path.

---

### Option 1-A: Amazon Kinesis Data Streams ✅ CHOSEN

Events are written to a Kinesis shard via the AWS SDK v2 async client or KPL. Each
consumer (Firehose, Lambda, EventBridge) reads independently from the stream.

| Aspect | Detail |
|--------|--------|
| Ordering | Per-shard FIFO — critical for forensic replay |
| Delivery | At-least-once; configurable retention (1–365 days) |
| Throughput | 1 MB/s or 1,000 records/s per shard (extendable) |
| Fan-out | Enhanced Fan-Out: each consumer gets dedicated 2 MB/s throughput |
| Replay | Full stream replay for up to 365 days |

**Cost (100M events/day, avg 500 bytes/event):**

| Item | Rate | Monthly estimate |
|------|------|-----------------|
| Shard hours (1 shard) | $0.015/shard-hour | ~$11 |
| PUT payload units | $0.014/million units (25KB each) | ~$3 |
| Extended retention (optional, 7 days) | $0.023/shard-hour extra | ~$17 |
| Enhanced Fan-Out (3 consumers) | $0.015/shard-hour + $0.013/GB | ~$25 |
| **Total** | | **~$56/month** |

**References:**
- Pricing: https://aws.amazon.com/kinesis/data-streams/pricing/
- Developer Guide: https://docs.aws.amazon.com/streams/latest/dev/introduction.html
- Enhanced Fan-Out: https://docs.aws.amazon.com/streams/latest/dev/enhanced-consumers.html
- KPL (Kinesis Producer Library): https://docs.aws.amazon.com/streams/latest/dev/developing-producers-with-kpl.html

---

### Option 1-B: Amazon SQS

Standard queue (or FIFO queue) receiving events from the gateway.

| Aspect | Detail |
|--------|--------|
| Ordering | FIFO queue guarantees order per MessageGroupId only |
| Delivery | At-least-once (standard) / exactly-once (FIFO) |
| Fan-out | Requires SNS in front for multiple consumers — added complexity |
| Replay | No — messages deleted after consumption |

**Cost (100M events/day):**

| Item | Rate | Monthly estimate |
|------|------|-----------------|
| API requests | $0.40/million (standard) | ~$40 |
| FIFO requests | $0.50/million | ~$50 |
| **Total** | | **~$40–50/month** |

**Verdict: Rejected.** No replay capability — breaks forensic requirements (FR4-2).
Fan-out to multiple consumers requires SNS layering. Kinesis is purpose-built for
ordered, replayable event streams.

**References:**
- SQS Pricing: https://aws.amazon.com/sqs/pricing/
- SQS vs Kinesis: https://docs.aws.amazon.com/whitepapers/latest/build-secure-enterprise-ml-platform/amazon-sqs-vs-amazon-kinesis.html

---

### Option 1-C: Apache Kafka (MSK — Amazon Managed Streaming for Kafka)

Self-managed Kafka via Amazon MSK. Full Kafka semantics — partitions, consumer groups,
compaction, exactly-once semantics.

| Aspect | Detail |
|--------|--------|
| Ordering | Per-partition FIFO |
| Delivery | Configurable: at-least-once or exactly-once |
| Fan-out | Native consumer groups |
| Replay | Configurable retention (log compaction or time-based) |
| Ops overhead | Cluster provisioning, broker management, ZooKeeper/KRaft |

**Cost (3-broker cluster, minimum viable):**

| Item | Rate | Monthly estimate |
|------|------|-----------------|
| Broker instance (3× kafka.m5.large) | ~$0.193/hour each | ~$420 |
| Storage (3 TB) | $0.10/GB-month | ~$300 |
| **Total** | | **~$720/month** |

**Verdict: Rejected** for this scale. MSK cost is 10× Kinesis at our volume. Kinesis
provides equivalent semantics (ordered, replayable, fan-out) without the operational
overhead. MSK would be appropriate at 10B+ events/day or if the team already runs Kafka.

**References:**
- MSK Pricing: https://aws.amazon.com/msk/pricing/
- MSK Overview: https://docs.aws.amazon.com/msk/latest/developerguide/what-is-msk.html

---

### Option 1-D: Direct write to CloudWatch Logs (synchronous)

The interceptor writes structured JSON directly to CloudWatch Logs on every request.

**Verdict: Rejected.** Adds 10–50ms latency per request (network RTT). Any CloudWatch
outage blocks user requests. No fan-out to multiple consumers without additional tooling.

**References:**
- CloudWatch Logs Pricing: https://aws.amazon.com/cloudwatch/pricing/

---

## 2. Long-Term Archive Storage

### Problem
Audit events must be stored immutably for 7 years (financial regulation), be queryable
for forensics, and be cost-efficient at scale (100M events/day × 365 days × 7 years).

---

### Option 2-A: Amazon S3 + Object Lock + Parquet + Athena ✅ CHOSEN

Events land via Kinesis Firehose as Parquet files partitioned by `year/month/day`.
S3 Object Lock (WORM) in Compliance mode enforces 7-year retention. Athena provides
serverless SQL over the Parquet files.

| Aspect | Detail |
|--------|--------|
| Immutability | Object Lock Compliance mode — not even root can delete before expiry |
| Encryption | KMS CMK, SSE-S3, or SSE-KMS |
| Query | Athena SQL — columnar Parquet means fast predicate pushdown |
| Cost model | Storage: pay-per-GB. Queries: pay-per-TB-scanned |

**Cost (100M events/day, ~500 bytes/event compressed to Parquet ~150 bytes):**

| Item | Rate | Monthly estimate |
|------|------|-----------------|
| S3 Standard (first 30 days, ~450 GB) | $0.023/GB | ~$10 |
| S3 Intelligent-Tiering (30 days → cold) | $0.0125/GB | ~$150/month at steady state (7yr archive) |
| S3 Object Lock (no extra cost) | — | $0 |
| Athena queries (forensic, low-frequency) | $5.00/TB scanned | ~$5/month |
| **Total (steady state)** | | **~$165/month** |

**References:**
- S3 Pricing: https://aws.amazon.com/s3/pricing/
- S3 Object Lock: https://docs.aws.amazon.com/AmazonS3/latest/userguide/object-lock.html
- S3 Intelligent-Tiering: https://aws.amazon.com/s3/storage-classes/intelligent-tiering/
- Athena Pricing: https://aws.amazon.com/athena/pricing/
- Parquet with Firehose: https://docs.aws.amazon.com/firehose/latest/dev/record-format-conversion.html

---

### Option 2-B: Amazon S3 + Glacier Deep Archive

Cold archive only — no hot query capability. Events written to Glacier Deep Archive
directly after ingest.

| Aspect | Detail |
|--------|--------|
| Cost | $0.00099/GB-month — cheapest AWS storage |
| Retrieval | 12–48 hours (Bulk restore) — unsuitable for forensics |
| Query | Not queryable without restore — Athena cannot query Glacier directly |

**Cost (100M events/day, 7 years):**

| Item | Rate | Monthly estimate |
|------|------|-----------------|
| Glacier Deep Archive | $0.00099/GB | ~$7/month at steady state |
| Restore for forensic query | $0.0025/GB | Variable — potentially expensive for large queries |

**Verdict: Rejected as sole store.** Retrieval latency (12–48h) makes it unsuitable for
real-time or near-real-time forensic queries. Viable as a **second tier** after 1 year
via S3 Lifecycle rules (Intelligent-Tiering handles this automatically).

**References:**
- Glacier Pricing: https://aws.amazon.com/s3/pricing/ (Glacier section)
- Glacier retrieval options: https://docs.aws.amazon.com/amazonglacier/latest/dev/downloading-an-archive-two-steps.html

---

### Option 2-C: Amazon DynamoDB

Events written to DynamoDB with `eventId` as partition key and `timestamp` as sort key.

| Aspect | Detail |
|--------|--------|
| Query | Fast key-based lookups; poor for range scans across large datasets |
| Immutability | No built-in WORM — requires application-level enforcement |
| Cost at scale | On-demand: $1.25/million writes → ~$3,750/month at 100M/day |

**Verdict: Rejected.** Cost is ~20× S3. No built-in immutability. Full-table forensic
scans (e.g. "all events by userId in a time range") are expensive and slow.

**References:**
- DynamoDB Pricing: https://aws.amazon.com/dynamodb/pricing/

---

## 3. Hot Query Layer (SOC / Real-Time Search)

### Problem
SOC analysts need to search recent audit events (last 30 days) with sub-second latency
using full-text queries and aggregations. Athena (S3) is too slow for interactive SOC use.

---

### Option 3-A: Amazon OpenSearch Service ✅ CHOSEN

Lambda indexes events into OpenSearch in real time from the Kinesis stream. SOC uses
OpenSearch Dashboards (Kibana-compatible) for search and alerting.

| Aspect | Detail |
|--------|--------|
| Search latency | Sub-second full-text and aggregation queries |
| SOC tooling | OpenSearch Dashboards — no code required to write detection queries |
| Alerting | Built-in alerting monitors with Slack/PagerDuty webhooks |
| Retention | 30-day rolling window (older events in S3/Athena) |

**Cost (3-node cluster, 30-day window, ~150 GB hot data):**

| Item | Rate | Monthly estimate |
|------|------|-----------------|
| 3× r6g.large.search | ~$0.167/hour each | ~$360 |
| EBS storage (150 GB × 3) | $0.135/GB-month | ~$61 |
| **Total** | | **~$420/month** |

**OpenSearch Serverless alternative:**

| Item | Rate | Monthly estimate |
|------|------|-----------------|
| OCU (indexing + search, ~4 OCU) | $0.24/OCU-hour | ~$345 |
| Storage | $0.024/GB-month | ~$4 |
| **Total** | | **~$350/month** |

**References:**
- OpenSearch Pricing: https://aws.amazon.com/opensearch-service/pricing/
- OpenSearch Serverless: https://docs.aws.amazon.com/opensearch-service/latest/developerguide/serverless.html
- OpenSearch Alerting: https://opensearch.org/docs/latest/observing-your-data/alerting/index/
- OpenSearch Dashboards: https://opensearch.org/docs/latest/dashboards/index/

---

### Option 3-B: Amazon CloudWatch Logs Insights

Audit events written to CloudWatch Logs; SOC queries via Logs Insights.

| Aspect | Detail |
|--------|--------|
| Query syntax | CloudWatch Logs Insights query language — less expressive than Lucene/KQL |
| SOC tooling | No dashboarding native to CloudWatch — requires CloudWatch Dashboard setup |
| Cost | $0.005/GB ingested + $0.005/GB scanned per query |

**Cost (100M events/day, ~50 GB/day):**

| Item | Rate | Monthly estimate |
|------|------|-----------------|
| Ingestion (50 GB/day × 30) | $0.50/GB | ~$750 |
| Query (100 GB scanned/month) | $0.005/GB | ~$0.50 |
| **Total** | | **~$750/month** |

**Verdict: Rejected.** 2× more expensive than OpenSearch Serverless for ingestion alone.
Query language is less powerful for SOC use cases. No rich dashboarding without
additional tooling.

**References:**
- CloudWatch Pricing: https://aws.amazon.com/cloudwatch/pricing/
- Logs Insights: https://docs.aws.amazon.com/AmazonCloudWatch/latest/logs/AnalyzingLogData.html

---

### Option 3-C: Self-managed Elasticsearch on EC2

Run Elasticsearch cluster on EC2 for full control.

**Verdict: Rejected.** Operational overhead (patching, scaling, snapshots) is
significant. AWS OpenSearch Service provides managed Elasticsearch/OpenSearch with
less ops burden at comparable cost.

---

## 4. Real-Time SOC Alerting

### Problem
SOC rules must fire within 5 seconds of an event matching a condition (e.g. financial
mutation without MFA). Rules must be maintainable by the SOC team, not just engineers.

---

### Option 4-A: Amazon EventBridge Rules ✅ CHOSEN (primary)

Events forwarded from Kinesis via an EventBridge Pipe. SOC rules defined as JSON
pattern-matching rules in EventBridge. Matches trigger SNS → PagerDuty/Slack.

| Aspect | Detail |
|--------|--------|
| Latency | Near-real-time — sub-second from Kinesis publish to alert |
| Rule authoring | JSON pattern matching — engineers manage via IaC (Terraform/CDK) |
| Scalability | Fully managed, scales with event volume |
| Rule complexity | Limited to pattern matching — no stateful rules (e.g. rate-based) |

**Cost (100M events/day, ~1% rule matches = 1M matches/month):**

| Item | Rate | Monthly estimate |
|------|------|-----------------|
| Events published | $1.00/million | ~$100 |
| EventBridge Pipes | $0.40/million events | ~$40 |
| SNS notifications | $0.50/million | ~$0.50 |
| **Total** | | **~$140/month** |

**References:**
- EventBridge Pricing: https://aws.amazon.com/eventbridge/pricing/
- EventBridge Pipes: https://docs.aws.amazon.com/eventbridge/latest/userguide/eb-pipes.html
- EventBridge Patterns: https://docs.aws.amazon.com/eventbridge/latest/userguide/eb-event-patterns.html

---

### Option 4-B: OpenSearch Alerting ✅ CHOSEN (secondary — Planned R5-1)

SOC-authored detection monitors defined in OpenSearch Dashboards UI. Triggered on
indexed data with a configurable check interval (e.g. every 30 seconds).

| Aspect | Detail |
|--------|--------|
| Latency | 30s–60s delay (check interval) — not real-time |
| Rule authoring | Lucene/KQL in Dashboards UI — SOC-friendly, no code |
| Stateful rules | Supports aggregation-based rules (e.g. rate thresholds, anomaly detection) |
| Best for | SOC-authored patterns, trend detection, behaviour baselines |

**Cost:** Included in OpenSearch Service cost (Option 3-A) — no additional charge.

**References:**
- OpenSearch Alerting: https://opensearch.org/docs/latest/observing-your-data/alerting/index/
- OpenSearch Monitors: https://opensearch.org/docs/latest/observing-your-data/alerting/monitors/

---

### Option 4-C: AWS Lambda per-event rules engine

Every Kinesis event triggers a Lambda function that evaluates a hardcoded rules engine.

| Aspect | Detail |
|--------|--------|
| Latency | Real-time — Lambda triggered per batch from Kinesis |
| Rule authoring | Code — requires engineer involvement to add/change rules |
| Flexibility | Full programmatic flexibility (stateful, ML-based rules possible) |
| Ops | Cold-start latency; function deployment pipeline required |

**Cost (100M events/day):**

| Item | Rate | Monthly estimate |
|------|------|-----------------|
| Lambda invocations | $0.20/million | ~$20 |
| Lambda duration (128MB, 100ms avg) | $0.0000166667/GB-second | ~$17 |
| **Total** | | **~$37/month** |

**Verdict: Retained as part of dual-layer strategy.** Lambda is cheapest and most
flexible for critical real-time rules managed by engineers. EventBridge is preferred
for pattern matching; Lambda for stateful/complex rules. OpenSearch Alerting for SOC
self-service.

**References:**
- Lambda Pricing: https://aws.amazon.com/lambda/pricing/
- Lambda with Kinesis: https://docs.aws.amazon.com/lambda/latest/dg/with-kinesis.html

---

## 5. Audit Interceptor — Logging Approach

### Problem
The GraphQL Gateway intercepts every request. The audit path must not add measurable
latency to the GraphQL response.

---

### Option 5-A: Asynchronous in-process queue + virtual-thread drain worker ✅ CHOSEN

`ArrayBlockingQueue(100k)` decouples the hot path from I/O. A Java 21 virtual-thread
worker drains the queue and writes to Kinesis. Interceptor calls non-blocking `offer()`.

| Aspect | Detail |
|--------|--------|
| Hot-path overhead | < 1ms (enqueue only) — validated at 55k RPS |
| Back-pressure | Queue full → drop + metric. Zero-loss: replace `offer()` with circuit breaker |
| Shutdown safety | `@PreDestroy` drains queue for up to 5s on SIGTERM |
| JDK dependency | Java 21 virtual threads (Project Loom) — no external library |

**References:**
- Java 21 Virtual Threads (JEP 444): https://openjdk.org/jeps/444
- ArrayBlockingQueue: https://docs.oracle.com/en/java/docs/api/java.base/java/util/concurrent/ArrayBlockingQueue.html
- Spring @PreDestroy: https://docs.spring.io/spring-framework/docs/current/javadoc-api/org/springframework/context/annotation/Bean.html

---

### Option 5-B: Synchronous write to Kinesis on every request

The interceptor calls `KinesisAsyncClient.putRecord()` and blocks (or awaits) the
response before returning.

| Aspect | Detail |
|--------|--------|
| Hot-path overhead | 5–50ms per request (Kinesis network RTT) |
| Risk | Any Kinesis degradation directly impacts GraphQL response latency |

**Verdict: Rejected.** Violates NFR2 (< 1ms interceptor overhead).

---

### Option 5-C: Sidecar agent (Fluent Bit) reading stdout

Application logs structured JSON to stdout. Fluent Bit sidecar container reads it and
forwards to Kinesis/CloudWatch.

| Aspect | Detail |
|--------|--------|
| Code change | Zero — no interceptor needed |
| PII risk | Audit events mixed with operational logs on stdout; PII masking must happen before logging |
| Permissions | Permission claims must be extracted downstream (unreliable) |
| Structured enrichment | Fragile — depends on log parsing |

**Verdict: Rejected.** Separation of concerns violated. Permission enrichment at capture
time is a hard requirement (FR2-2).

**References:**
- Fluent Bit on ECS: https://docs.aws.amazon.com/AmazonECS/latest/developerguide/firelens-using-fluentbit.html

---

## 6. PII Handling Strategy

### Problem
The audit log captures GraphQL variables which may contain raw PII (names, emails,
addresses). GDPR requires data minimisation. The audit log must never store raw PII.

---

### Option 6-A: Static field-name redaction (`[REDACTED]`) ✅ CHOSEN (current)

`PiiMaskingService` maintains a `Set<String>` of known PII field names. Matching fields
are replaced with `[REDACTED]` before dispatch. Recursive masking covers nested maps.

| Aspect | Detail |
|--------|--------|
| Complexity | Low — O(n) map traversal |
| Correlation | Field values are irrecoverable — cannot correlate across events |
| Coverage | Static set — new PII fields require code change |

**Cost:** Zero — in-process, no external calls.

**References:**
- GDPR Article 5 (data minimisation): https://gdpr-info.eu/art-5-gdpr/
- GDPR Article 17 (right to erasure): https://gdpr-info.eu/art-17-gdpr/

---

### Option 6-B: Deterministic SHA-256 + salt hashing (Planned — R4-2)

Correlatable fields (e.g. `userId`) are hashed with a stable per-deployment salt.
Values can be correlated across events without exposing raw identifiers.

| Aspect | Detail |
|--------|--------|
| Correlation | Yes — same input always produces same hash within a deployment |
| Reversibility | No — one-way hash |
| Re-identification risk | Low with sufficient salt; high with weak salt |

**Cost:** Zero — in-process SHA-256.

**References:**
- NIST SHA-256: https://csrc.nist.gov/publications/detail/fips/180/4/final
- GDPR pseudonymisation: https://gdpr-info.eu/recitals/no-26/

---

### Option 6-C: AWS KMS field-level encryption (Planned — R4-3)

PII field values encrypted with a KMS-managed DEK before being written to the audit
event. Per-user DEK allows GDPR erasure by deleting the key.

| Aspect | Detail |
|--------|--------|
| Reversibility | Yes — decrypt with the DEK |
| GDPR erasure | Delete DEK → all encrypted records become unreadable (crypto-shredding) |
| Hot-path latency | KMS API call per request → 1–5ms overhead (violates NFR2 if synchronous) |
| Mitigation | Cache decrypted DEK in-memory with TTL; async KMS calls |

**Cost (100M events/day, 1 KMS call per unique DEK per session):**

| Item | Rate | Monthly estimate |
|------|------|-----------------|
| KMS API calls (GenerateDataKey) | $0.03/10,000 calls | Variable by unique sessions |
| KMS CMK | $1.00/month per key | ~$1 |
| **Total** | | **~$5–50/month depending on session volume** |

**References:**
- AWS KMS Pricing: https://aws.amazon.com/kms/pricing/
- KMS Envelope Encryption: https://docs.aws.amazon.com/kms/latest/developerguide/concepts.html#enveloping
- KMS GenerateDataKey: https://docs.aws.amazon.com/kms/latest/APIReference/API_GenerateDataKey.html
- Crypto-shredding for GDPR: https://aws.amazon.com/blogs/security/handling-data-erasure-requests-in-your-data-lake-with-amazon-s3-find-and-forget/

---

### Option 6-D: AWS Macie (detection only)

Amazon Macie scans S3 buckets for PII and generates findings. Does not prevent PII
from being written — it detects after the fact.

**Verdict: Complementary, not a replacement.** Macie is useful as a safety net to
detect any PII that escapes the interceptor. Not a substitute for in-process masking.

**References:**
- AWS Macie: https://aws.amazon.com/macie/
- Macie Pricing: https://aws.amazon.com/macie/pricing/

---

## 7. Immutability & Tamper-Evidence

### Problem
The audit trail is only trustworthy if it cannot be altered by an attacker or insider.
Regulatory requirements mandate 7-year immutable retention.

---

### Option 7-A: S3 Object Lock (WORM) + KMS CMK ✅ CHOSEN

S3 Object Lock in Compliance mode prevents deletion or modification by any user
including root for the configured retention period. KMS CMK signs all records.

| Aspect | Detail |
|--------|--------|
| Compliance mode | Cannot be disabled even by account root during retention period |
| Governance mode | Can be overridden by privileged users — not suitable for audit |
| KMS CMK | Signing key controlled by SCTT; separate from encryption key |
| CloudTrail monitoring | All S3/Kinesis control-plane API calls logged; alerts on tampering |

**Cost:**

| Item | Rate | Monthly estimate |
|------|------|-----------------|
| S3 Object Lock | No additional charge | $0 |
| KMS CMK | $1.00/month per key + $0.03/10,000 API calls | ~$5/month |
| CloudTrail | First trail free; additional $2.00/100k events | ~$0–5/month |

**References:**
- S3 Object Lock: https://docs.aws.amazon.com/AmazonS3/latest/userguide/object-lock.html
- S3 Object Lock Compliance mode: https://docs.aws.amazon.com/AmazonS3/latest/userguide/object-lock-overview.html#object-lock-retention-modes
- AWS KMS CMK: https://docs.aws.amazon.com/kms/latest/developerguide/concepts.html#customer-cmk
- CloudTrail Pricing: https://aws.amazon.com/cloudtrail/pricing/

---

### Option 7-B: Hash chaining on events (Planned — R4-1)

Each `AuditEvent` includes `previousHash = SHA-256(previousEvent)`. Any tampering
with an event invalidates all subsequent hashes — detectable by verifying the chain.

| Aspect | Detail |
|--------|--------|
| Tamper detection | Cryptographic — any modification detectable |
| Sequential dependency | Events must be produced sequentially per partition (shard) |
| Overhead | One SHA-256 per event — nanoseconds |

**Cost:** Zero — in-process hashing.

**References:**
- Hash chaining concept (blockchain ancestry): https://en.wikipedia.org/wiki/Hash_chain
- SHA-256 (FIPS 180-4): https://csrc.nist.gov/publications/detail/fips/180/4/final

---

### Option 7-C: AWS QLDB (Quantum Ledger Database)

Purpose-built immutable, cryptographically verifiable ledger. Native hash chaining.

| Aspect | Detail |
|--------|--------|
| Immutability | Built-in — journal is append-only, cryptographically verifiable |
| Query | PartiQL — SQL-compatible |
| Throughput | Limited — not designed for 100M events/day write throughput |
| Cost | $0.30/million write I/Os |

**Cost (100M events/day):**

| Item | Rate | Monthly estimate |
|------|------|-----------------|
| Write I/Os | $0.30/million | ~$900 |
| Storage | $0.30/GB-month | ~$300 |
| **Total** | | **~$1,200/month** |

**Verdict: Rejected.** Cost is ~5× our entire chosen stack. Throughput limits at
scale are a concern. QLDB is designed for financial transaction ledgers, not
high-throughput audit logging.

**References:**
- QLDB Pricing: https://aws.amazon.com/qldb/pricing/
- QLDB Overview: https://docs.aws.amazon.com/qldb/latest/developerguide/what-is.html

---

## 8. Cost Summary — Chosen Stack vs. Alternatives

| Component | Chosen | Alternative (cheapest rejected) | Delta |
|-----------|--------|--------------------------------|-------|
| Ingestion | Kinesis ~$56/month | SQS ~$45/month | +$11 (Kinesis wins on replay) |
| Archive | S3 + Athena ~$165/month | DynamoDB ~$3,750/month | -$3,585 |
| Hot search | OpenSearch ~$350/month | CloudWatch Logs Insights ~$750/month | -$400 |
| Alerting | EventBridge + Lambda ~$177/month | QLDB (if used for ledger) ~$1,200/month | -$1,023 |
| Immutability | S3 Object Lock + KMS ~$5/month | QLDB ~$1,200/month | -$1,195 |
| **Total chosen** | **~$753/month** | | |
| **Total if worst alternatives chosen** | **~$5,745/month** | | |

> The chosen stack is ~7.6× cheaper than the worst combination of rejected alternatives
> while meeting all functional and non-functional requirements.

---

## 9. Decision Summary

| Area | Chosen | Key reason |
|------|--------|------------|
| Ingestion | Kinesis Data Streams | Ordered, replayable, native fan-out |
| Archive | S3 + Object Lock + Athena | WORM immutability, cheapest at scale, SQL queries |
| Hot search | OpenSearch Service | Sub-second SOC queries, built-in alerting |
| Alerting | EventBridge + OpenSearch Alerting (dual-layer) | Real-time + SOC self-service |
| Interceptor | Async queue + virtual threads | < 1ms hot-path overhead |
| PII | Static redaction (+ SHA-256 planned) | Zero latency, in-process, GDPR compliant |
| Immutability | S3 Object Lock + KMS CMK | Compliance mode, regulatory grade |
