# Decisions

One entry per important design choice: the context, the options, what was chosen and what it costs. These are called Architecture Decision Records (ADRs). An accepted entry is never edited; if a decision changes, a new entry replaces it.

| # | Decision | Status |
|---|---|---|
| [ADR-001](#adr-001--kafka-is-the-backbone) | Kafka is the backbone | Accepted |
| [ADR-002](#adr-002--two-services-api-and-worker) | Two services: `api` and `worker` | Accepted |
| [ADR-003](#adr-003--ingest-replies-202-after-the-kafka-write-no-postgres-on-the-ingest-path) | Ingest replies 202 after the Kafka write; no Postgres on the ingest path | Accepted |
| [ADR-004](#adr-004--postgres-history-is-written-only-by-a-history-writer-reading-kafka) | Postgres history is written only by a history writer reading Kafka | Accepted |
| [ADR-005](#adr-005--circuit-breaker-and-rate-limit-state-live-in-redis) | Circuit breaker and rate-limit state live in Redis | Accepted |
| [ADR-006](#adr-006--blocking-code-on-virtual-threads-not-reactive) | Blocking code on virtual threads, not reactive | Accepted |
| [ADR-007](#adr-007--fan-out-runs-in-kafka-transactions-delivery-does-not) | Fan-out runs in Kafka transactions; delivery does not | Accepted |
| [ADR-008](#adr-008--delivery-uses-a-hand-written-consumer-loop-with-per-partition-offset-tracking) | Delivery uses a hand-written consumer loop with per-partition offset tracking | Accepted |
| [ADR-009](#adr-009--apache-httpclient-5-with-an-ssrf-checking-dns-resolver) | Apache HttpClient 5 with an SSRF-checking DNS resolver | Accepted |
| [ADR-010](#adr-010--dashboard-sign-in-api-key-exchanged-for-a-session-cookie) | Dashboard sign-in: API key exchanged for a session cookie | Accepted |
| [ADR-011](#adr-011--dashboard-react-spa-in-this-repository-served-by-the-api) | Dashboard: React SPA in this repository, served by the api | Accepted |
| [ADR-012](#adr-012--dashboard-stats-from-an-hourly-rollup-written-by-the-history-writer) | Dashboard stats from an hourly rollup written by the history writer | Accepted |

---

## ADR-001 — Kafka is the backbone

**Context.** Hookline must accept bursts quickly, never lose an accepted event (NFR-1), keep accepting events while receivers are slow or down, fan each event out, scale delivery across instances (NFR-6), and replay history. At the target load that means ~5,000 events/s in and ~10,000 deliveries/s out (02).

**Options.**

1. **Postgres as a queue** (`SELECT … FOR UPDATE SKIP LOCKED`). Simple, one less system, and per-job delays and acknowledgements are easy. But every delivery and retry becomes an insert, update and delete on one hot table: lock contention, table bloat and vacuum pressure, on the same database that serves history queries. At ~35,000 row writes/s it would be the bottleneck.
2. **A traditional broker** (RabbitMQ, SQS, Redis streams). Has delayed delivery and per-message acknowledgement. But messages are gone once consumed, so there's no replay, and adding another reader means changing the producer.
3. **Kafka.** An append-only replicated log. High write throughput, partitions for parallel consumers, any number of independent consumer groups reading the same data, replay by offset. But no per-message delay, no per-message acknowledgement (offsets advance in order), parallelism capped by partition count, and heavier to operate.

**Decision.** Kafka.

**Consequences.**
- Ingest is decoupled from delivery: backlogs grow in Kafka, not in failures.
- The history writer reads the same topics as fan-out and delivery without anyone publishing twice (ADR-004).
- **We must build delayed retries ourselves:** one topic per delay plus pause/resume (step 04).
- **We must handle head-of-line blocking:** a slow message holds back its partition (step 04).
- Honest note: at this project's scale a Postgres queue would also work. Kafka is chosen because the workload is write-heavy, bursty, fans out, and benefits from replay.

---

## ADR-002 — Two services: `api` and `worker`

**Context.** The work has two very different load profiles. Ingest and management are inbound HTTP, CPU-bound, and must answer fast. Fan-out, delivery and history writing are driven by Kafka backlogs and are dominated by waiting on receivers.

**Options.**

1. **One service (monolith).** Simplest to run, but ingest and delivery would scale together, and a delivery backlog would compete with ingest for the same CPU.
2. **Five services** (ingest, dispatcher, delivery, log writer, management), as in the original plan. Each stage scales on its own, but most of the extra work is deployment plumbing rather than design.
3. **Two services:** `api` (ingest + management) and `worker` (fan-out, delivery, retry tiers, history writer as separate consumer groups).

**Decision.** Two services.

**Consequences.**
- The split matches the two scaling signals: `api` scales on CPU and request rate; `worker` scales on Kafka backlog.
- Inside `worker`, each role has its own consumer group, so any role can be moved into its own service later without changing a topic.
- Fewer things to build, deploy and monitor; more time for the hard parts.

---

## ADR-003 — Ingest replies 202 after the Kafka write; no Postgres on the ingest path

**Context.** NFR-1 says an event must never be lost once `202` is returned. NFR-2 wants ingest p99 under 50 ms. The question is what "stored durably" means and which store the ingest call writes to.

**Options.**

1. **Write to Postgres, then publish to Kafka** from the same request. This is a *dual write*: if the process crashes between the two, the stores disagree.
2. **Write to Postgres with a transactional outbox:** insert the event and an "outbox" row in one transaction; a relay process publishes outbox rows to Kafka. Correct, but puts a database commit (and later a delete) on every ingest call, and makes Postgres the throughput limit for ingest.
3. **Write only to Kafka** with `acks=all`, `enable.idempotence=true` and `min.insync.replicas=2`; reply `202` after Kafka confirms. Postgres is filled later from Kafka.

**Decision.** Option 3.

**Consequences.**
- One write per event on the ingest path; ingest throughput is limited by Kafka, not Postgres.
- Kafka is the source of truth for events in transit; it must be configured for durability (3 replicas, 2 in sync).
- A freshly sent event may not appear in history queries for a moment (eventually consistent).
- The idempotency check in Redis must be designed so a failed Kafka write never leaves a "seen" key behind (step 04).

---

## ADR-004 — Postgres history is written only by a history writer reading Kafka

**Context.** History (events, deliveries, attempts) causes ~35,000 row writes/s at peak (02). If fan-out and delivery wrote to Postgres directly, a slow database would slow down deliveries.

**Options.**

1. **Each stage writes its own rows** (fan-out writes deliveries, delivery writes attempts). Simple, but Postgres speed now limits delivery speed, and every stage needs batching logic.
2. **One history writer** consumes `events`, `deliveries` and `attempts`, and upserts rows in batches.

**Decision.** Option 2.

**Consequences.**
- Fan-out and delivery never write to Postgres. If Postgres is slow or down, deliveries continue and history catches up later.
- One place to tune batching, and one Postgres write path to benchmark.
- History is eventually consistent.
- Records arrive from three topics in no guaranteed order (an attempt can arrive before its delivery row). Every write must be an idempotent upsert that tolerates this (step 04).

---

## ADR-005 — Circuit breaker and rate-limit state live in Redis

**Context.** Several worker instances deliver to the same endpoint. The circuit breaker (FR-15), rate limit (FR-14) and in-flight cap (02, C2) must count across all of them.

**Options.**

1. **In memory per instance** (e.g. Resilience4j). No network hop, but each of N instances has its own circuit and its own limit. With 10 instances, a dead endpoint gets hit 10 times as often and the rate limit is 10 times too high.
2. **Redis, updated atomically with Lua scripts.** One shared view; about one extra round trip (<1 ms) per attempt.

**Decision.** Redis with Lua scripts. Checking the circuit, taking a rate-limit token and reserving an in-flight slot happen in one script call.

**Consequences.**
- Limits hold no matter how many workers run.
- Redis is on the delivery path: what happens when it is down (fail open or closed) must be decided (step 05, open question Q1).
- ~20,000 Redis ops/s at peak: a fraction of one instance (02).

---

## ADR-006 — Blocking code on virtual threads, not reactive

**Context.** Little's Law in 02 shows up to 15,000 HTTP calls in flight when receivers hang. Platform threads cannot hold that many blocked calls cheaply.

**Options.**

1. **A fixed thread pool.** Simple, but either too small (calls queue up) or very large (memory and scheduling cost).
2. **Reactive (Spring WebFlux, non-blocking I/O).** Scales, but the code is harder to write, read and debug.
3. **Virtual threads (Java 21+, recommended 24+)** with ordinary blocking code and `java.net.http.HttpClient`.

**Decision.** Virtual threads on Java 25, Spring MVC with `spring.threads.virtual.enabled=true`.

**Consequences.**
- Simple blocking code; thousands of concurrent calls cost a few KB each.
- Concurrency must be limited on purpose (the per-endpoint in-flight cap), because nothing limits it by accident any more.
- Watch for pinned virtual threads (JFR can detect them) during load tests.

---

## ADR-007 — Fan-out runs in Kafka transactions; delivery does not

**Context.** If fan-out crashes after publishing deliveries but before committing its offset, the event is processed again and every delivery is published twice, so receivers get duplicate POSTs. Kafka transactions can commit produced messages and consumer offsets atomically, but only when both input and output are Kafka.

**Options.**

1. **No transactions anywhere.** Simplest; duplicates after fan-out crashes.
2. **Transactions in fan-out only.** Fan-out is Kafka → Kafka, so it can be exactly-once.
3. **Transactions in delivery too.** The HTTP call can't be part of a Kafka transaction, and committing in order would bring back head-of-line blocking (ADR-008).

**Decision.** Option 2.

**Consequences.**
- No duplicate deliveries from fan-out crashes.
- Readers of `deliveries` use `isolation.level=read_committed`; messages become visible when a transaction commits (a few ms later).
- A clear interview answer: exactly-once where the output is Kafka, at-least-once where the output is an HTTP call.

---

## ADR-008 — Delivery uses a hand-written consumer loop with per-partition offset tracking

**Context.** `deliveries` is keyed by `endpointId`, so ~200 endpoints share each partition. Processing and committing in order means a slow receiver holds up every record behind it. Spring Kafka's `@KafkaListener` commits in order, and its out-of-order option (`asyncAcks`) pauses the consumer until the whole previous poll is acknowledged. With 10% slow endpoints, almost every poll would wait for one, which breaks NFR-4.

**Options.**

1. **`@KafkaListener`, in order.** Simplest; head-of-line blocking on every slow record.
2. **`@KafkaListener` with `asyncAcks`.** Records run concurrently, but the next poll still waits for the slowest record of the previous one.
3. **Confluent Parallel Consumer library.** Solves this, but hides the mechanism this project is meant to show.
4. **A plain `KafkaConsumer` loop:** each record runs on its own virtual thread as soon as it is polled; a per-partition tracker commits only up to the oldest unfinished record; a window pauses a partition that gets too far ahead; the same loop pauses retry partitions until their head record is due.

**Decision.** Option 4.

**Consequences.**
- A slow receiver holds back the offset *commit*, not the *work*: other endpoints' deliveries go out immediately.
- After a crash, up to one window of records per partition is re-processed (duplicates, never loss).
- More code to own and test: `OffsetTracker`, `DeliveryConsumerLoop`, `PartitionPauser`. That code is the main thing this project demonstrates.
- Retry tiers need no separate machinery.
- Stretch goal: benchmark against Option 3.

---

## ADR-009 — Apache HttpClient 5 with an SSRF-checking DNS resolver

**Context.** FR-16 requires blocking URLs that resolve to internal addresses, at delivery time as well as at registration. Resolving a host, checking the IP, and then letting the HTTP client resolve it again leaves a gap: a hostile DNS server can answer with a public IP for the check and an internal one for the connection (DNS rebinding). This replaces the HTTP client named in ADR-006; the virtual-thread decision is unchanged.

**Options.**

1. **`java.net.http.HttpClient` + check before calling.** No dependency, but the client resolves again on its own; the gap stays open.
2. **`java.net.http.HttpClient` + a JVM-wide resolver (JDK `InetAddressResolverProvider`).** Closes the gap, but filters every lookup in the JVM, including Kafka, Postgres and Redis on private Docker addresses.
3. **Apache HttpClient 5** with a custom `DnsResolver` on its connection manager. The resolver checks the addresses, and the client connects to exactly those addresses. It applies only to webhook calls.

**Decision.** Option 3, using the classic (blocking) API on virtual threads (Java 24+ removes the pinning of virtual threads inside `synchronized` blocks, which older client code uses).

**Consequences.**
- The check and the connection use the same DNS answer: rebinding is closed.
- ~~Per-route connection limits double as the per-endpoint in-flight cap.~~ Revised in M8: endpoints that share a host share a route, so the per-route limit let one endpoint starve others on its host and caused duplicate deliveries (04-LLD §4.8, connection pool). The per-route limit is now as high as the total; the Redis lease is the per-endpoint cap.
- One extra dependency.

## ADR-010 — Dashboard sign-in: API key exchanged for a session cookie

**Context.** The dashboard ([08](08-dashboard.md)) is used by people at a tenant, but Hookline has no concept of a person: a tenant is identified by its API key (FR-1), and tenants are created by the operator with a script. The browser needs some way to prove which tenant it acts for.

**Options.**

1. **Paste the key; the page keeps it** (in `sessionStorage`) and sends it as `Authorization: Bearer`. Nothing new on the server. The full-access key sits where any script running in the page can read it, for as long as the tab is open.
2. **Exchange the key for a session.** The key is sent once to `POST /v1/session`; the server answers with a random session id in an `HttpOnly`, `Secure`, `SameSite=Strict` cookie that page scripts can't read, and which expires after 8 h. Small: one table, three routes, one more branch in the authentication filter.
3. **User accounts.** People with email and password (or Google sign-in), several per tenant, invitations, roles, and API keys managed in the UI. What a commercial product does; about a milestone of work that has nothing to do with webhook delivery.

**Decision.** Option 2. It keeps Hookline's identity model (a tenant is its key) and handles the browser side properly: the key is used once and never stored client-side, and the session is short-lived and revocable.

**Consequences.**
- Anyone holding the key can sign in; there are no individual users, audit trail per person or roles. Option 3 can be added later on top of the same session mechanism.
- Cookie authentication brings CSRF into scope: handled by `SameSite=Strict` plus a required custom header on changing requests (08 §3.1).
- Sessions live in Postgres (`dashboard_sessions`, only token hashes), cached for 30 s per api instance, so a sign-out takes up to 30 s to reach other instances.
- Machine clients are unaffected: a `Bearer` header still wins.

## ADR-011 — Dashboard: React SPA in this repository, served by the api

**Context.** The dashboard should look and behave like current webhook providers' pages (fast tables, filters in the URL, live refresh, charts). The backend is Java only so far.

**Options.**

1. **Server-rendered pages in the api** (Thymeleaf + htmx). No Node toolchain; plainer UI and less interactive.
2. **A React single-page app in a separate repository.** Independent releases, but the browser then talks to another origin: the session cookie needs `SameSite=None`, the api needs CORS with credentials, and API changes and their UI land in two repositories.
3. **A React single-page app in this repository** (`dashboard/`), built by Gradle and served by the api at `/dashboard`.

**Decision.** Option 3, with TypeScript, Vite, TanStack Query and a client generated from `openapi.yaml`.

**Consequences.**
- One origin: the cookie works with `SameSite=Strict`, and no CORS is configured. In development, Vite proxies `/v1` to the api for the same effect.
- The UI's types come from the same `openapi.yaml` as the API, so a contract change that breaks the UI fails its build.
- The build gains a Node step (Node downloaded by the Gradle plugin); `-PskipDashboard` keeps backend-only builds fast.
- The api jar also serves static files, so it sets the security headers for them (CSP, frame and referrer policies).

## ADR-012 — Dashboard stats from an hourly rollup written by the history writer

**Context.** The dashboard shows each endpoint's and the tenant's last 24 h: attempts succeeded, failed and skipped per hour, success rate, dead deliveries. An endpoint at its default limit of 50 deliveries/s makes 4.3 million attempts a day.

**Options.**

1. **Count the raw `attempts` rows** on each request. No new state, but each page view of a busy endpoint scans millions of rows.
2. **Prometheus.** The worker already has delivery metrics, but per-endpoint labels for every tenant's endpoints would multiply the series count, and tenants would read their data from an operator tool.
3. **Hourly counters per endpoint in Postgres**, incremented by the history writer in the same transaction that inserts the attempts.

**Decision.** Option 3: table `endpoint_stats_hourly (endpoint_id, hour, tenant_id, succeeded, failed, skipped, dead)`.

**Consequences.**
- A stats request reads at most 24 rows per endpoint (168 for a week).
- Counters must not double-count when a batch is processed again after a rebalance: they are incremented only from rows the `on conflict do nothing` insert actually added (`returning`).
- Hourly granularity only; anything finer reads the attempts.
- One more upsert in the history writer's batch transaction.
