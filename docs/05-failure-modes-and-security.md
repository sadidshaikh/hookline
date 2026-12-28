# 05 — Failure modes and security

| | |
|---|---|
| Status | Accepted |
| Author | Sadid Shaikh |
| Date | 2026-12-20 |
| Related | [03 — Architecture](03-architecture.md) · [04 — Low-level design](04-low-level-design.md) |

For each part of the system: what happens when it is slow, down or misbehaving, and what Hookline does about it. Then the security threats and how each is handled.

The rule behind every answer: **never lose an accepted event (NFR-1). When in doubt, wait and let the backlog sit in Kafka, rather than drop or guess.**

## 1. Failure modes

### 1.1 Kafka

| Failure | Impact | Behaviour | Detected by |
|---|---|---|---|
| 1 of 3 brokers down | Partitions it led need a new leader (a few seconds) | Writes still succeed with 2 in-sync replicas. Producers retry; the idempotent producer prevents duplicates from those retries. Ingest p99 spikes briefly. | Under-replicated partitions, ingest latency |
| 2 of 3 brokers down | Fewer than `min.insync.replicas=2` copies | Writes are refused. Ingest returns `503`, so nothing is acknowledged and nothing is lost. Consumers stall. | Ingest 5xx rate |
| Disk filling up | Brokers stop accepting writes | Retention: 7 days on main topics, longer than the 7.5 h retry window. | Disk usage |

### 1.2 Redis (open question Q1)

| Use | If Redis is down | Why |
|---|---|---|
| Ingest idempotency | **Fail open:** skip the check, publish, reply `202` | Deterministic event IDs (04-LLD §1) make a duplicate publish harmless: same deliveries, same `webhook-id`, rows dedupe. Ingest stays available. |
| Delivery gate (circuit, rate limit, in-flight cap) | **Fail closed:** the record waits on its virtual thread and retries the gate with backoff (100 ms → 2 s). Windows fill, partitions pause, the backlog stays in Kafka. | Without the gate there is no rate limit and no circuit, so receivers could be flooded the moment Redis blips. Waiting loses nothing, and Redis restarts in seconds. |
| Result script (after the HTTP call) | Ignore the error and carry on publishing the outcome | The lease expires on its own after 20 s; one missed circuit update is harmless. |

Detected by: Redis health check, gate error counter (`hookline.delivery.gate.errors`).

Seen in M6: with Redis frozen for 12 s, the worker made no calls (40 gate errors, 5 deliveries waiting) and delivered all 5 within seconds of it returning. Redis has no persistence, so a restart forgets circuits, leases and buckets: every circuit starts closed and every bucket full. Accepted: that state rebuilds within seconds of real traffic.

### 1.3 PostgreSQL

| Part | If Postgres is down | Behaviour |
|---|---|---|
| Ingest | Keeps working for known API keys and apps | Caches serve the last good value while a refresh fails (Caffeine `refreshAfterWrite`). A key never seen before gets `503`. |
| Management and history API | `503` | — |
| Fan-out and delivery | Keep working for cached endpoints | Same stale-on-error caches. A cache miss waits and retries; the record is never skipped. |
| History writer | Stops writing; retries the batch with backoff, without limit | The backlog waits in Kafka (7-day retention) and drains when Postgres returns. |

Detected by: Postgres health check, history-writer lag.

Seen in M6: with Postgres stopped, 5 new events for a known app were accepted, fanned out and delivered from the caches; the history writer wrote all rows after Postgres came back.

### 1.4 Hookline's own processes

| Failure | Behaviour | Result |
|---|---|---|
| `api` crashes before Kafka confirms | Client gets no reply and retries | Nothing was accepted, so nothing is lost |
| `api` crashes after Kafka confirms, before replying | Client retries | With an idempotency key: same `eventId`, no duplicate. **Without a key: a second event.** Tenants are told to always send keys. |
| `worker` stopped gracefully (deploy, scale-down) | Finishes in-flight work (up to 20 s), commits, leaves the group | No duplicates |
| `worker` killed hard | Its partitions move to other workers; uncommitted records run again | Duplicate POSTs with the same `webhook-id`; rarely a delivery continues on two paths (04-LLD §4.9) |
| Unexpected exception on a record (a bug) | Retried in place 3 times with backoff, then routed to the next tier with outcome `INTERNAL_ERROR` | A bug can't loop forever or block a partition. If it affects everything, deliveries end dead after 7.5 h and are replayed after the fix. |
| Unparseable record | Sent to `hookline.poison`, offset marked done | Visible for inspection; never blocks a partition |

### 1.5 Receivers

| Behaviour | Defence |
|---|---|
| Down or erroring | Retries with backoff; the circuit opens after 10 consecutive failures; failed deliveries move to retry topics and stop holding the main partitions |
| Hanging, or dripping the response slowly | Apache HttpClient's response timeout applies per read, not to the whole call, so a **15 s total deadline** is enforced by cancelling the request from a timer; the in-flight cap limits how many calls can hang at once |
| Huge response body | Only the first 1 KB is read |
| Redirect (possibly to an internal address) | Redirects are never followed |
| Rate-limiting us (429) | `Retry-After` honoured; doesn't count against the circuit |
| Comes back after an outage | One probe first (half-open); then the rate limit spreads the backlog out; jitter spreads retries |
| Gone for good (410) | Delivery dead; endpoint disabled |

### 1.6 System-wide

| Failure | Behaviour | Detected by |
|---|---|---|
| Backlog grows faster than it drains | Kafka holds it; workers scale up to the partition count | Consumer lag and **lag age** (how old the oldest unprocessed message is) |
| Clock differences between machines | Due times may be off by the skew (seconds); the gate uses Redis `TIME`, so limits are unaffected | NTP on every machine |

### Where duplicates can happen

At-least-once means duplicates exist. This is the complete list, and the chaos test counts them:

1. A worker is killed after the POST but before committing the offset.
2. A partition is revoked while a call is still running after the 20 s grace period.
3. An event is sent without an idempotency key, and `api` crashes after Kafka confirms.
4. Redis is down during ingest and a client retries.

Cases 1, 2 and 4 keep the same `webhook-id`, so receivers drop them. Case 3 is a new event, which is why tenants should always send idempotency keys.

## 2. Alerts

A short list, each tied to an SLO:

| Alert | Condition | SLO |
|---|---|---|
| Ingest errors | 5xx rate > 1% for 2 min | NFR-1 |
| Ingest slow | p99 > 50 ms for 5 min | NFR-2 |
| Delivery falling behind | Lag age on `deliveries` > 60 s | NFR-3 |
| History falling behind | Lag age on `history` > 5 min | NFR-11 |
| Dead deliveries spiking | DLQ rate > 1% of deliveries for 10 min | FR-11 |
| Poison records | Any record on `hookline.poison` | — |
| Dependency down | Kafka, Postgres or Redis health check failing | — |

Note for lag on transactional topics (`deliveries`, `retry.*`): every committed transaction leaves a commit marker that takes one offset but holds no message. A fully caught-up consumer can therefore show a lag of 1 per partition indefinitely. Lag and lag-age alerts must ignore a lag of 1 on these topics, or measure age from the last *message*, not the last offset (seen in M4).

### 2.1 How each alert is measured (M7)

Rules: `deploy/compose/prometheus/alerts.yml`. Locally there is no Alertmanager; firing alerts show at `localhost:9090/alerts` and on the dashboard (`localhost:3000`, folder Hookline, read-only without login).

| Alert | Prometheus expression reads | Notes |
|---|---|---|
| Ingest errors | `hookline_ingest_requests_seconds_count{outcome=~"unavailable\|error"}` ÷ all | 4xx outcomes don't count |
| Ingest slow | p99 of `hookline_ingest_requests_seconds` (accepted) | histogram buckets |
| Delivery falling behind | `hookline_delivery_lag_age_seconds` | measured by the worker, not from offsets (below) |
| History falling behind | `hookline_history_lag_age_seconds` | oldest record of a batch not yet written; keeps growing while Postgres is down |
| Dead deliveries spiking | `hookline_delivery_dead_total` ÷ `hookline_fanout_deliveries_total` | `dead` has a `reason` tag |
| Poison records | `kafka_topic_partition_current_offset{topic="hookline.poison"}` increased | from kafka-exporter |
| Dependency down | split into 4: `up` of api/worker, `kafka_brokers`, Redis error counters, Hikari connection timeouts | Spring health isn't exported as a metric, so each uses what its callers see |

**Delivery lag age** = now − produce time of the oldest first-try record a consumer loop has started and not finished. The loop dispatches everything it polls at once, so the records running now are the front of the backlog: with a 10-minute backlog they were produced 10 minutes ago, and when caught up the age stays near 0. A stuck partition keeps its oldest record in flight, so the age grows. Retry and deferred records are left out (they wait on purpose); how late they start after their due time is `hookline_delivery_retry_lateness_seconds`. A worker that isn't running reports nothing; offset lag from kafka-exporter (`kafka_consumergroup_lag`, where `-1` means "no committed offset yet") and the `up` alert cover that case.

Other metrics on the dashboard: `hookline_delivery_e2e_latency_seconds` (event accepted → 2xx, first tries of original deliveries only: a retry's latency is mostly its tier delay, a replay's is however old the event is), `hookline_delivery_attempts_total{outcome}`, `hookline_delivery_gate_decisions_total{decision}`, `hookline_circuit_transitions_total{to}`, `hookline_delivery_http_seconds`, `hookline_delivery_inflight`, `hookline_delivery_paused_partitions{reason}`.

**Logs:** JSON (Elastic Common Schema) in every profile except `local`, which stays plain text. `eventId`, `deliveryId` and `endpointId` are set in the MDC while a record or request is handled, so they appear as fields on every line about it. Payloads and secrets are never logged; Spring Kafka's send-failure log prints a record value only as `byte[<length>]`.

## 3. Security

### What needs protecting

API keys · endpoint signing secrets · event payloads · Hookline's internal network.

### Threats and defences

| Threat | Defence |
|---|---|
| Stolen API key from the database | Only SHA-256 hashes are stored; keys are 32 random bytes, shown once |
| Guessing API keys | 256-bit random keys make guessing infeasible |
| One tenant reading another's data | Every query filters by `tenant_id` from the authenticated key; other tenants' resources return `404`; an integration test per endpoint checks this |
| Making Hookline call internal services (SSRF) | Address checks at registration and inside the HTTP client's DNS resolver; no redirects (04-LLD §4.8, ADR-009) |
| Forged webhooks sent to receivers | HMAC-SHA256 signature with a per-endpoint secret |
| Re-sending a captured webhook later | Signed timestamp, receivers reject anything older than 5 minutes; `webhook-id` dedupe |
| Timing attack on signature checks | Constant-time comparison in `hookline-verify` |
| Secrets or payloads leaking through logs | Never logged; logs carry IDs only. Secrets never go into Kafka: the worker reads them from its endpoint cache |
| Oversized or deeply nested request bodies | 64 KB limit enforced before parsing; Jackson's default nesting limits |
| Malicious receiver responses | 1 KB read limit, 15 s deadline, no redirects |
| Header or log injection through `eventType` | Strict pattern `^[a-z0-9_]+(\.[a-z0-9_]+)*$` |

### Accepted risks (v1)

- Signing secrets are stored in plain text in Postgres. A real system would encrypt them (envelope encryption with a key management service).
- Kafka, Postgres and Redis use no authentication or TLS; they are reachable only on a private Docker network.
- The API is served over plain HTTP locally and on the private benchmark network; a real deployment terminates TLS at a load balancer.
- No per-tenant ingest quotas: one tenant can use all ingest capacity.
