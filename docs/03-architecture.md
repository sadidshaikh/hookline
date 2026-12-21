# 03 — High-level architecture

| | |
|---|---|
| Status | Accepted |
| Author | Sadid Shaikh |
| Date | 2026-12-20 |
| Previous | [02 — Capacity estimation](02-capacity.md) |
| Decisions | [DECISIONS.md](DECISIONS.md) |

## 1. Overview

Hookline is two Spring Boot services around Kafka:

- **`api`** accepts events and management calls. It replies `202` as soon as an event is safely in Kafka.
- **`worker`** does everything after that: fans each event out into deliveries, calls the receivers, schedules retries, and writes history to Postgres.

Kafka sits between every stage, so a slow stage builds a backlog instead of failing the stage before it. Postgres holds configuration and history. Redis holds small, fast, shared state: idempotency keys, circuit breakers and rate limits.

## 2. Diagram

```mermaid
flowchart LR
    T["Tenant (PayFast)"] -->|"POST events<br/>manage, query, replay"| API["api"]
    API -->|"idempotency keys"| R[("Redis")]
    API -->|"config CRUD,<br/>history queries"| PG[("PostgreSQL")]
    API -->|"produce"| KE[["hookline.events"]]
    API -->|"replay"| KD

    KE --> FO["worker: fan-out"]
    FO -.->|"endpoint config<br/>(cached)"| PG
    FO -->|"one per endpoint"| KD[["hookline.deliveries"]]

    KD --> DW["worker: delivery"]
    DW <-->|"circuit, rate limit,<br/>in-flight cap"| R
    DW -->|"signed POST"| RCV["Receivers (ShoeStore)"]
    DW -->|"failed"| KR[["hookline.retry.1 … 5"]]
    KR -->|"when due"| DW
    DW -->|"gave up"| DLQ[["hookline.dlq"]]
    DW -->|"every attempt"| KA[["hookline.attempts"]]

    KE --> HW["worker: history writer"]
    KD --> HW
    KA --> HW
    HW -->|"batched upserts"| PG
```

Double-bordered boxes are Kafka topics. Cylinders are databases.

## 3. Components

| Component | Responsibility | Reads / writes | Scales on |
|---|---|---|---|
| `api` | Authenticate tenants; validate events; ingest idempotency; publish events; CRUD for apps and endpoints; history queries; replay | Redis, Kafka, Postgres | CPU (stateless; add instances behind a load balancer) |
| `worker` · fan-out | Read an event, find the endpoints whose filter matches, publish one delivery per endpoint | Kafka, Postgres (config, cached in memory) | `events` backlog |
| `worker` · delivery | Check circuit, rate limit and in-flight cap; sign; POST; route the result to done, a retry tier, or the DLQ; publish an attempt record | Kafka, Redis, receivers | `deliveries` backlog |
| `worker` · retry tiers | Hold each retry until it is due, then hand it to the delivery logic (same consumer loop and group as delivery; 04-LLD §4) | Kafka | retry backlog |
| `worker` · history writer | Turn events, deliveries and attempts into Postgres rows, in batches | Kafka, Postgres | `attempts` backlog |
| Kafka (3 brokers) | Durable buffer between every stage | — | Partitions (see 02) |
| PostgreSQL | Config (tenants, apps, endpoints) and history (events, deliveries, attempts) | — | Single instance in v1 |
| Redis | Idempotency keys; per-endpoint circuit, rate limit and in-flight counters | — | Single instance in v1 |
| `mock-receiver` (test only) | Fake receivers: healthy, slow, flaky, down, rate-limiting, gone | — | — |

Each `worker` role is its own Kafka **consumer group**, so the roles read independently and could be split into separate services later without changing any topic.

## 4. Kafka topics

| Topic | Key | Written by | Read by |
|---|---|---|---|
| `hookline.events` | `appId` | `api` | fan-out, history writer |
| `hookline.deliveries` | `endpointId` | fan-out, `api` (replay) | delivery, history writer |
| `hookline.retry.1` … `.5` | `endpointId` | delivery | delivery (retry tiers) |
| `hookline.deferred` | `endpointId` | delivery (rate limit or in-flight cap reached) | delivery |
| `hookline.dlq` | `endpointId` | delivery | operators, alerting |
| `hookline.attempts` | `deliveryId` | delivery | history writer |
| `hookline.poison` | — | history writer (records it can't parse) | operators |

Partition counts are in [02, section 3](02-capacity.md#3-kafka). All topics use 3 replicas with `min.insync.replicas=2`.

## 5. Where data lives

| Data | Store | Written by | Why there |
|---|---|---|---|
| Tenants, applications, endpoints (config) | Postgres | `api`, synchronously | Low volume, needs constraints and transactions |
| Events, deliveries, attempts (history) | Postgres | history writer only, in batches | Queryable history; kept off the hot path (ADR-004) |
| Events and deliveries in transit | Kafka | `api`, fan-out, delivery | Durable buffer; replayable (ADR-001) |
| Idempotency keys | Redis (24 h TTL) | `api` | Fast check on every ingest call |
| Circuit breaker, rate limit, in-flight count per endpoint | Redis | delivery | Must be shared by every worker instance (ADR-005) |
| Endpoint config cache, API key cache | In-memory (Caffeine), short TTL | `api`, `worker` | Avoid a database read per event |

## 6. Main flows

**A. Send an event.** PayFast calls `POST /v1/apps/shoestore/events`.

1. `api` checks the API key (cache, then Postgres) and validates the body.
2. If an idempotency key was sent, `api` checks Redis. A key that was already completed returns the original `eventId` with `200`.
3. `api` publishes the event to `hookline.events` and waits for Kafka to confirm it is stored on at least 2 brokers.
4. `api` replies `202 {eventId}`.

**B. Fan out.**

1. Fan-out reads the event and looks up ShoeStore's active endpoints whose filter matches the event type.
2. For each one it publishes a delivery to `hookline.deliveries`. The delivery ID is computed from `(eventId, endpointId)`, so re-processing produces the same IDs.
3. The produced deliveries and the consumer offset commit in one Kafka transaction, so fan-out is exactly-once within Kafka (ADR-007).

**C. Deliver.**

1. Delivery reads the delivery and asks Redis, in one atomic call, whether the circuit is closed, a rate-limit token is available and the in-flight cap is not reached.
2. If yes, it signs the payload and POSTs it, with strict timeouts. If the endpoint is at its rate limit or in-flight cap, the delivery waits briefly or goes to `hookline.deferred` for 5 s, without using up a retry.
3. It publishes the result to `hookline.attempts`, then routes the delivery:
   - **2xx:** done.
   - **Retryable failure:** to the next retry topic.
   - **Last attempt failed, or `410 Gone`:** to `hookline.dlq`.

**D. Wait and retry.** Each retry topic has one fixed delay. Its consumer looks at the oldest message. If it is not due yet, the consumer pauses that partition until it is, then resumes and runs flow C. No database polling.

**E. Write history.** The history writer reads events, deliveries and attempts, and upserts them into Postgres in batches. Tenant-facing history is therefore eventually consistent: normally behind by well under a second.

**F. Replay.** `api` reads the dead delivery and its event payload from Postgres and publishes it to `hookline.deliveries` again with a fresh retry budget. Flow C takes over.

## 7. Scaling

| Part | How it scales | Limit |
|---|---|---|
| `api` | Add instances; it holds no state | CPU, Kafka produce rate |
| `worker` | Add instances; Kafka spreads partitions across them | Partition count per topic (48 for `deliveries`) |
| Kafka | Add brokers and partitions | Not near its limit at the target load (02) |
| Postgres | Batched writes; single instance in v1 | First thing to break at 10× (02, section 9) |
| Redis | Single instance in v1 | Redis Cluster sharded by `endpointId` at 10× |

## 8. How failures are contained (summary)

Detailed per-component analysis is in step 05.

- **A receiver is slow or down.** Strict timeouts limit the damage of each call. The circuit breaker stops calls after repeated failures. Failed deliveries move to retry topics, so they stop holding up the main `deliveries` partitions.
- **A worker crashes.** Kafka reassigns its partitions to other workers, and unfinished messages are re-read. Deterministic IDs and upserts make re-processing harmless; receivers may see a duplicate `webhook-id`.
- **A Kafka broker dies.** Every partition has 3 copies, and writes need 2. Leaders move to surviving brokers, and ingest keeps working.
- **Postgres is slow or down.** Deliveries keep flowing, because only the history writer and config reads depend on it. History falls behind and catches up afterwards.

## 9. Tech stack

| Layer | Choice | Why |
|---|---|---|
| Language | Java 25 (LTS) | Virtual threads; Spring Boot strongly recommends Java 24+ for them |
| Framework | Spring Boot 4.x, Spring MVC on virtual threads, Spring for Apache Kafka | Blocking code that scales like async code; simpler than WebFlux |
| Messaging | Apache Kafka 4.x (KRaft) | ADR-001 |
| Database access | `JdbcTemplate` batch upserts + Flyway migrations | Full control over batching on hot paths |
| Cache / shared state | Caffeine (in-process), Redis via Lettuce + Lua scripts | ADR-005 |
| HTTP client | Apache HttpClient 5 (classic API) | Pluggable DNS resolver closes the SSRF DNS-rebinding gap (ADR-009); works with virtual threads |
| Observability | Micrometer → Prometheus → Grafana; JSON logs | Every resume number comes from these |
| Testing | JUnit 5, Testcontainers (Kafka, Postgres, Redis) | Real dependencies in tests |
| Load testing | k6 | Scriptable, constant-arrival-rate scenarios |
| Run | Docker Compose (dev and benchmark) | One command to start everything |
| Build | Gradle (Kotlin DSL), multi-module: `common`, `api`, `worker`, `mock-receiver` | One repo, shared code in `common` |
