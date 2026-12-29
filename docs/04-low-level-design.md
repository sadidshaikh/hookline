# 04 — Low-level design

| | |
|---|---|
| Status | Accepted |
| Author | Sadid Shaikh |
| Date | 2026-12-20 |
| Related | [04 — Data model](04-data-model.md) · [API contract](api/openapi.yaml) · [03 — Architecture](03-architecture.md) · [DECISIONS.md](DECISIONS.md) |

How each part works inside: messages, algorithms, state machines, concurrency, and the code structure. Section numbers here are referenced from other docs as "04-LLD §n".

## 1. Identifiers and Kafka messages

### Identifiers

| ID | How it is made | Why |
|---|---|---|
| `eventId` | UUIDv7 (time-ordered). **If the request has an idempotency key**, a name-based UUID of `(tenantId, appId, idempotencyKey)` instead | Same key → same `eventId`, even if Redis forgets the key (§2) |
| `deliveryId` | Name-based UUID of `(eventId, endpointId)` | Re-processing an event produces the same deliveries; it is also the `webhook-id` receivers dedupe on |
| `attemptId` | UUIDv7, generated when an attempt runs | Each real try is its own row |

### Messages

JSON, one object per Kafka record, each with a version field `v`. JSON keeps things readable in `kafka-ui` and needs no schema registry; a version field lets the format change safely later.

**`EventMessage`** on `hookline.events`, key `appId`:

```json
{ "v": 1, "eventId": "…", "tenantId": "…", "appId": "…", "eventType": "payment.succeeded",
  "payload": { "paymentId": "pay_123", "amount": 2000 }, "idempotencyKey": "order-42",
  "createdAt": "2026-12-20T10:00:00.123Z" }
```

**`DeliveryMessage`** on `hookline.deliveries`, `hookline.retry.N`, `hookline.deferred` and `hookline.dlq`, key `endpointId`:

```json
{ "v": 1, "deliveryId": "…", "eventId": "…", "tenantId": "…", "appId": "…", "endpointId": "…",
  "eventType": "payment.succeeded", "payload": { … }, "eventCreatedAt": "…",
  "replayNo": 0, "attemptNo": 1, "tier": 0, "dueAt": 1766224830000,
  "deadReason": null }
```

- `attemptNo`: the number this try will have (1-based, never reset within a replay cycle).
- `tier`: how much of the retry budget is used. 0 = first try; 5 = last try (§4.1).
- `dueAt`: epoch ms before which the try must not run. Absent on `hookline.deliveries`.
- The payload travels with the delivery (open question Q4), so the worker never reads Postgres to deliver. Cost: ~13 MB/s on Kafka at peak (02), well within capacity.

**`AttemptMessage`** on `hookline.attempts`, key `deliveryId`:

```json
{ "v": 1, "attemptId": "…", "deliveryId": "…", "eventId": "…", "tenantId": "…", "appId": "…",
  "endpointId": "…", "eventCreatedAt": "…", "replayNo": 0, "attemptNo": 2,
  "outcome": "SERVER_ERROR", "statusCode": 503, "latencyMs": 120, "error": null,
  "responseSnippet": "Service Unavailable", "startedAt": "…",
  "deliveryStatus": "retrying", "nextAttemptAt": "…", "deadReason": null }
```

It carries everything needed to create the delivery row too, because it may reach the history writer before the delivery message does (04-data-model §2).

## 2. Ingest

### Request handling

1. **Authenticate.** SHA-256 the bearer token and look the hash up (Caffeine cache, 60 s TTL, then Postgres). Unknown → `401`.
2. **Resolve the app** by `(tenantId, appUid)` (cached). Unknown → `404`.
3. **Validate.** `eventType` matches `^[a-z0-9_]+(\.[a-z0-9_]+)*$`, `payload` is a JSON object, body ≤ 64 KB. Otherwise `400` or `413`.
4. **Idempotency** (if `idempotencyKey` is present), below.
5. **Publish** an `EventMessage` and block (on the virtual thread) until Kafka confirms, with a 5 s timeout. Failure or timeout → `503` with `Retry-After: 1`.
6. Reply `202 {"eventId": …}`.

Producer settings: `acks=all`, `enable.idempotence=true`, `compression.type=lz4`, `linger.ms=5`, `batch.size=64KB`. Topics use `min.insync.replicas=2`, so a confirmed write exists on at least 2 brokers.

Fail-fast settings, so a Kafka outage becomes a `503` in seconds instead of a hung request: `max.block.ms=2000` (wait for metadata inside `send()`; the default is 60 s), `request.timeout.ms=3000`, `delivery.timeout.ms=5000` (equal to the publish timeout; the request waits 1 s longer so it reads the producer's final verdict). Redis commands are rejected immediately while Redis is disconnected (Lettuce `REJECT_COMMANDS`), so fail-open ingest stays fast during a Redis outage.

**Body hash** (for 200 vs 422): SHA-256 of `eventType` + `\n` + the payload re-serialized compactly. Whitespace differences don't matter; a different field order counts as a different body.

### Idempotency without losing events

The original plan set the key **before** publishing; if the publish then failed, the client's retry was told "already done" for an event that never existed. The fixed algorithm:

```mermaid
sequenceDiagram
    participant C as PayFast
    participant A as api
    participant R as Redis
    participant K as Kafka
    C->>A: POST /events (idempotencyKey=K, body)
    A->>R: SET idem:…:K "PENDING:eventId:hash" NX EX 60
    alt key was free
        R-->>A: OK
        A->>K: publish EventMessage
        alt Kafka confirms
            K-->>A: ack
            A->>R: SET idem:…:K "DONE:eventId:hash" EX 86400
            A-->>C: 202 {eventId}
        else Kafka fails
            A->>R: delete key only if it still holds our PENDING value (Lua)
            A-->>C: 503 Retry-After: 1
        end
    else key exists
        R-->>A: current value
        A-->>C: DONE + same hash → 200 {original eventId}<br/>DONE + different hash → 422<br/>PENDING → 409 (retry shortly)
    end
```

**The remaining crash window.** If `api` crashes after Kafka confirms but before writing `DONE`, the `PENDING` key expires after 60 s and a client retry publishes again. Because `eventId` is derived from the key, the second publish has the **same** `eventId`, so it produces the same `deliveryId`s, the same `webhook-id`s, and `on conflict do nothing` rows. Redis is a fast filter; deterministic IDs are what make it correct.

## 3. Fan-out

A `@KafkaListener` in batch mode on `hookline.events`, group `fanout`, **inside a Kafka transaction** (ADR-007):

1. For each event, get the app's active endpoints from the cache (Caffeine, keyed by `appId`, refreshed every 30 s, loaded from `endpoints_app_active`).
2. Keep those whose `event_types` is empty or contains the event type.
3. For each one, send a `DeliveryMessage` (`tier` 0, `attemptNo` 1, `replayNo` 0) to `hookline.deliveries`, keyed by `endpointId`.
4. The transaction commits the produced messages and the consumer offsets together. A crash before the commit aborts both, so a re-run never creates duplicate deliveries. This is exactly-once **within Kafka**, which is possible here because the input and output are both Kafka. It is not possible in delivery, where the output is an HTTP call (§4).

Every consumer of `deliveries` and `retry.*` uses `isolation.level=read_committed`, so it never sees messages from an aborted transaction.

Endpoints created or changed within the last 30 s may not be seen yet (cache refresh). That is documented behaviour.

Failure handling (implemented in M4):

- **A failure anywhere in the batch aborts the whole transaction** and the batch is fetched again. Retries use backoff (200 ms doubling to 10 s) **without limit**: Spring's default after-rollback processor gives up after 10 tries, which would drop events, so it is replaced. An event is never skipped because of a failure.
- **Cache miss while Postgres is down:** the load throws, the batch aborts and waits. Apps already cached keep fanning out (stale-on-error, 05 §1.3).
- **Cache rules** (`StaleOnErrorCache`, used for both endpoint caches in the worker): after 30 s the next read reloads *before* answering; if that fails, the last good value is served and the reload retried at most every 5 s; nothing older than 1 h is served. Caffeine's `refreshAfterWrite` was not enough: the first read after the interval still returns the old value, so on a quiet app the list could be up to an hour old and a new endpoint could miss events (found in M5).
- **Unreadable event record:** copied to `hookline.poison` (with source topic, partition, offset and error headers) and skipped. This is the only skip.
- **Crashed producer:** `transaction.timeout.ms` = 10 s (default 60 s). Until the coordinator aborts a dead producer's open transaction, `read_committed` readers can't read past it on those partitions, so this bounds the stall.
- **`transactional.id` prefix** is unique per process (`hookline-fanout-<instance-id>-`), as Spring Kafka's EOS mode V2 requires.

Verified in M4: 200 events queued in front of an event for an uncached app, then Postgres stopped. The batch rolled back on every retry, leaving 1,710 aborted copies in the log that no `read_committed` reader saw. After Postgres returned, exactly 200 deliveries became visible, each once.

## 4. Delivery engine

The core of the project. It reads `hookline.deliveries`, `hookline.retry.1…5` and `hookline.deferred` in one consumer group, `delivery`.

### 4.1 Retry schedule and topics

| Topic | Delay before the try | Tier of the try | Partitions |
|---|---|---|---|
| `hookline.deliveries` | none | 0 (attempt 1) | 48 |
| `hookline.retry.1` | 30 s | 1 | 12 |
| `hookline.retry.2` | 5 min | 2 | 12 |
| `hookline.retry.3` | 30 min | 3 | 12 |
| `hookline.retry.4` | 2 h | 4 | 12 |
| `hookline.retry.5` | 5 h | 5 (last) | 12 |
| `hookline.deferred` | 5 s | unchanged | 12 |
| `hookline.dlq` | — | dead | 3 |

- Six tries over about 7.5 hours (FR-9).
- **Jitter:** each `dueAt` gets a random +0–10% of the tier's delay. It is only added, never subtracted, and kept small, because records in a partition are processed in order: a record can be held behind an earlier one for at most the jitter window (it may run up to 10% late, never early).
- **Fast mode** (profile `fast-retries`): 1 s, 2 s, 5 s, 10 s, 20 s, deferred 1 s; circuit open time 2 s doubling to 15 s. The circuit must shrink with the ladder: the longest open time has to be shorter than the last retry gap (production: 30 min < 5 h), or a delivery can spend every try inside one open period. Found in M8: with the default 60 s doubling, a bulk replay right after an outage died again unsent on circuits still open for 240 s.
- **429 with `Retry-After`:** the delivery goes to the smallest tier whose delay is at least `Retry-After` (capped at tier 5), so every topic keeps a single fixed delay. **The tier never goes down:** the next tier is `max(tier + 1, that tier)`, so a receiver that answers "429, retry after 1 s" forever still ends after six tries (FR-9). Without `Retry-After` it is the next tier.
- **Lateness:** a try runs at or after its due time, never before. Measured in fast mode: up to ~1 s late on the first tier (a paused partition is fetched again only on the next fetch round), well under the jitter on longer tiers.

### 4.2 Why a hand-written consumer loop

Spring Kafka's `@KafkaListener` processes a poll's records and commits in order. Its out-of-order option (`asyncAcks`) pauses the consumer until every record from the previous poll is acknowledged. Either way, one slow receiver (2 s) stalls everything polled with it, and with 10% slow endpoints almost every poll contains one. That would break NFR-4. So the delivery engine is a plain `KafkaConsumer` loop with its own offset tracking (ADR-008).

### 4.3 The loop

One platform thread per consumer; each instance runs `hookline.worker.delivery.consumers` of them (default 4).

```
loop:
  records = consumer.poll(100 ms)
  for each record r (per partition, in order):
     if r.dueAt > now:                     # due-time gate
         consumer.seek(partition, r.offset)
         consumer.pause(partition)         # reason: NOT_DUE
         schedule resume(partition) at r.dueAt
         skip the rest of this partition's records in this poll
     else:
         tracker.started(partition, r.offset)
         executor.submit(() -> process(r))  # one virtual thread per record
  apply queued pause/resume requests       # KafkaConsumer is not thread-safe:
                                           # only this thread touches it
  every 1 s: consumer.commitAsync(tracker.committableOffsets())
```

- **Due time in a header.** Retry and deferred messages carry `dueAt` in the body and again in a Kafka header (`hookline-due-at`, 8-byte epoch ms), so the loop thread checks due times without parsing JSON.
- **One loop thread owns the consumer, the tracker and the pauser.** Worker threads report a finished record on a queue that the loop drains, so none of them needs a lock.
- **Never sleep instead of polling.** Pausing a partition still lets `poll()` run, so the consumer stays in the group. Sleeping past `max.poll.interval.ms` would trigger a rebalance.
- **Offset tracker.** Per partition, a sorted set of offsets still in flight. The committable offset is the smallest in-flight offset, or (if none) the highest seen + 1. A slow record holds back the *commit*, not the *work*: later records are sent to receivers immediately.
- **Window (backpressure).** If a partition has more than `W = 1,000` records polled but not committable, it is paused (reason: `WINDOW_FULL`) until it drops below `W/2`. This bounds memory and the number of re-sends after a crash.
- A partition resumes only when it has no pause reasons left.

### 4.4 Processing one record

```mermaid
flowchart TD
    A[DeliveryMessage] --> B{Endpoint in cache?}
    B -- deleted --> D1[dead: endpoint_deleted]
    B -- disabled --> D2[dead: endpoint_disabled]
    B -- active --> G["Gate (one Lua call):<br/>circuit · in-flight lease · token"]
    G -- circuit open --> S[record SKIPPED_CIRCUIT_OPEN<br/>route to next tier]
    G -- in-flight cap reached --> DF[send to hookline.deferred<br/>same tier, no attempt recorded]
    G -- no token, wait ≤ 1 s --> W[sleep on the virtual thread] --> G
    G -- no token, wait > 1 s --> DF
    G -- OK --> H[sign + POST]
    H --> CL[classify result §4.6]
    CL --> RS["Result Lua call:<br/>release lease · update circuit"]
    RS --> P["publish AttemptMessage<br/>+ routing message (retry / dlq), wait for acks"]
    S --> P
    D1 --> P
    D2 --> P
    P --> DONE[tracker.done offset]
```

An offset is marked done **only after** Kafka has confirmed the attempt record and the routing message. The two sends are not one transaction (that would cost a transaction per record); on a failure only the unconfirmed one is sent again. A send that timed out but did land is duplicated: a second attempt row is absorbed by its key, a second routing message runs the delivery twice with the same `webhook-id`.

Dead deliveries of every reason (not only `exhausted`) are copied to `hookline.dlq` with their `deadReason`, for inspection and the DLQ-rate alert. Replay reads Postgres, not the DLQ. A crash at any earlier point means the record is read again and retried: nothing is lost, and the worst case is a duplicate POST with the same `webhook-id`.

### 4.5 Gate and circuit breaker (Redis Lua)

**Gate script** (before the call), atomic, using Redis `TIME` so worker clocks don't matter:

1. **Circuit** (`ep:{id}:cb`)
   - `closed` → continue.
   - `open` and `now < open_until` → return `CIRCUIT_OPEN`.
   - `open` and `now ≥ open_until` → this caller becomes the **probe**: set `half_open`, `probe_until = now + 20 s`, continue.
   - `half_open` with a live probe → return `CIRCUIT_OPEN`. If `probe_until` has passed (the probe's worker died), this caller becomes the new probe.
2. **In-flight lease** (`ep:{id}:inflight`): remove expired leases; if count ≥ cap (default 25) → return `DEFER`; else add `attemptId` with expiry `now + 20 s`.
3. **Token bucket** (`ep:{id}:rl`): refill `tokens = min(burst, tokens + elapsed × rate)`; if `tokens < 1` → undo the lease, return `WAIT(ms)`; else `tokens -= 1`.
4. Return `OK`.

Implementation note (M6): the script decides all three checks first and writes only if all pass, so a refused call takes no lease, no token and no probe slot. Same result as "undo the lease", with nothing to undo. Scripts: `worker/src/main/resources/lua/gate.lua` and `result.lua`.

Fix found in M7 (step 0): the worker re-runs the gate script with the **same `attemptId`** when Redis doesn't answer in time. The first run may still have completed inside Redis and taken the lease. Without a check, the re-run counted that lease against the cap, could answer `DEFER`, and the lease then stayed taken for 20 s with no call behind it. Under load (many client timeouts) these leases filled the cap and nearly everything was deferred, which made more Redis calls and more timeouts. The script now first drops expired leases and, if `attemptId` already holds one, answers `OK` again (or `OK` as the probe if it is the probe) without taking a second token. Seen on the live M7 run: before the fix one endpoint sat at 25/25 leases while needing about 6; after it, every lease was free when the run ended.

**Result script** (after the call): remove the lease; update the circuit with `SUCCESS`, `FAILURE` or `NEUTRAL` (§4.6). It returns the state after and whether this result `opened` or `closed` the circuit; the worker counts those as `hookline.circuit.transitions{to}` (M7).

- In `half_open`, only the probe's own result counts. A `NEUTRAL` probe result (4xx, 429, 410: the receiver answered) closes the circuit but keeps `open_count`, so a relapse opens for longer.
- In `open`, results are ignored: they come from calls that started before it opened.
- If Hookline itself throws during the call (a bug), the result script is skipped: the lease expires after 20 s and a silent probe is replaced after its 20 s `probe_until`. Reporting a made-up outcome could close a circuit that should stay open.
- Fail closed applies to "Redis unreachable" (connection failure, timeout). Any other gate error is a bug and takes the in-place-retry path (05 §1.4).

```mermaid
stateDiagram-v2
    [*] --> Closed
    Closed --> Closed: success (failures = 0)
    Closed --> Open: 10th consecutive failure<br/>open for 60 s × 2^open_count (max 30 min)
    Open --> HalfOpen: open time passed<br/>next caller becomes the probe
    HalfOpen --> Closed: probe succeeds (open_count = 0)
    HalfOpen --> Open: probe fails (open time doubles)
```

Why the in-flight cap exists: a rate limit bounds calls *per second*, not calls *waiting*. 50/s to an endpoint that hangs for 15 s is 750 blocked calls (02, section 4). The cap is a bulkhead: one bad endpoint can hold at most 25 calls.

### 4.6 Classifying the result

| Result | Outcome | Circuit | Routing |
|---|---|---|---|
| 2xx | `SUCCEEDED` | success | done |
| 410 Gone | `GONE` | neutral | dead (`gone`); history writer disables the endpoint |
| 429 | `RATE_LIMITED` | neutral | tier ≥ `Retry-After` (§4.1) |
| 3xx (redirects are not followed), other 4xx | `CLIENT_ERROR` | neutral | next tier |
| 5xx | `SERVER_ERROR` | failure | next tier |
| Timeout, connection refused/reset, TLS error | `TIMEOUT` / `NETWORK_ERROR` | failure | next tier |
| Resolved to a blocked address (§4.8) | `BLOCKED` | neutral | dead (`ssrf_blocked`) |
| Circuit open (no HTTP call) | `SKIPPED_CIRCUIT_OPEN` | — | next tier |
| Endpoint disabled / deleted (no HTTP call) | `ENDPOINT_DISABLED` / `ENDPOINT_DELETED` | — | dead (`endpoint_disabled` / `endpoint_deleted`) |
| Unexpected exception in Hookline (a bug), after 3 in-place retries | `INTERNAL_ERROR` | neutral | next tier (05 §1.4) |

"Next tier" from tier 5 means dead (`exhausted`), sent to `hookline.dlq`. 4xx doesn't count against the circuit because the receiver is up and answering; it is a configuration problem, not an outage.

**Resolved open questions:**

- **Q2.** A try skipped because the circuit is open **does** use up a tier. The tier measures the time budget, and an open circuit means the endpoint is down for that time. It is recorded as an attempt with outcome `SKIPPED_CIRCUIT_OPEN`, so tenants can see why.
- **Q3.** A rate-limited try does **not** use up a tier. A wait of up to 1 s sleeps on the virtual thread (cheap, and it holds only the commit, not other records). A longer wait, or a full in-flight cap, sends it to `hookline.deferred` (5 s) unchanged.

### 4.7 Signing (Standard Webhooks)

```
POST <endpoint url>
content-type: application/json
user-agent: Hookline/1.0
webhook-id: <deliveryId>
webhook-timestamp: <unix seconds of this attempt>
webhook-signature: v1,<base64(HMAC-SHA256(secretBytes, id + "." + timestamp + "." + body))>

{"type":"payment.succeeded","timestamp":"<event createdAt>","data":{…payload…}}
```

- Secret format: `whsec_` + base64 of 32 random bytes from `SecureRandom`. The HMAC key is the decoded bytes.
- Each attempt gets a fresh timestamp, so receivers can reject anything older than 5 minutes (replay protection) and retries still pass.
- `hookline-verify` (in `common`) verifies signatures with a constant-time comparison (`MessageDigest.isEqual`). `mock-receiver` uses it, which proves signing end to end.

### 4.8 HTTP client and SSRF protection

Apache HttpClient 5, classic (blocking) API on virtual threads (ADR-009):

- **Custom `DnsResolver`.** It resolves the host and throws if **any** returned address is blocked. The connection is made to the addresses this resolver returned, so the check and the connection use the same lookup. That closes DNS rebinding, where a host resolves to a public IP at check time and an internal one at connect time.
- **Blocked ranges:** IPv4 `0.0.0.0/8`, `10.0.0.0/8`, `100.64.0.0/10`, `127.0.0.0/8`, `169.254.0.0/16` (includes cloud metadata), `172.16.0.0/12`, `192.0.0.0/24`, `192.168.0.0/16`, `198.18.0.0/15`, `224.0.0.0/4`, `240.0.0.0/4`; IPv6 `::/128`, `::1/128`, `fc00::/7`, `fe80::/10`, `ff00::/8`, and IPv4-mapped `::ffff:0:0/96` and NAT64 `64:ff9b::/96` (both checked as the inner IPv4 address, since connecting to them reaches it).
- **Local and benchmark mode:** `hookline.ssrf.allowed-hosts` lists the `mock-receiver` hosts, which live on private Docker networks. It is empty by default.
- The same validator runs in `api` when an endpoint is created or its URL changes (FR-16). Scheme must be `https` (`http` allowed only in local mode); no user info in the URL.
- Timeouts: connect 5 s, and a **total** deadline of 15 s per call. Apache HttpClient's response timeout applies per socket read, so a receiver dripping one byte at a time could hold a call forever; a timer cancels any call still running at 15 s. Redirects and automatic retries are disabled. Only the first 1 KB of the response body is read; 256 bytes are stored.
- Connection pool: max total = 10,000 per instance, and max per route (host:port) the same. Changed in M8: the design first set per route = in-flight cap (25), assuming one endpoint per host. Many endpoints can share a host (all mock endpoints do; in real life, many customers use the same platform's webhook host). With 25 per route, calls to `/hang` endpoints held the host's 25 connections for 15 s each, so calls to healthy endpoints on the same host waited for a connection, and that wait counted against their 15 s deadline. Some got a connection with almost no time left: the receiver answered 200, the deadline closed the connection first, and the retry delivered the webhook again (S3 on the laptop: 984 duplicates, 17.5%). The per-endpoint limit is the Redis in-flight lease (§4.5), which counts exactly; the pool no longer adds a per-host one.
- Response compression is off, so the 1 KB limit is on raw bytes (no decompression bomb). NUL characters are removed from the stored snippet and error text: Postgres rejects them in `text` columns, which would stall the history writer.
- HttpClient 5.6 calls `DnsResolver.resolve(host, port)` for every new connection; `SafeDnsResolver` overrides it explicitly. The resolver is skipped only for an `HttpHost` built with an `InetAddress`, which the client never does.

### 4.9 Rebalancing and shutdown

- `CooperativeStickyAssignor`, so a rebalance only moves the partitions that must move.
- **Partitions revoked:** stop dispatching their records, wait up to 20 s for their in-flight records, `commitSync` their committable offsets, drop their tracker state.
- **SIGTERM:** stop polling, wait up to 20 s for in-flight work, `commitSync`, close the producer. Docker `stop_grace_period: 30s`.
- Records still in flight after 20 s are re-read by the next owner. Result: duplicates, never loss.

**Known limitation (accepted).** If a worker is killed hard after publishing a record's routing message but before committing its offset, the record runs again and its delivery continues on two paths (two copies retrying). Receivers see duplicates with the same `webhook-id`, and history rows collapse into one by the precedence rule. Graceful shutdown avoids this; only hard kills cause it. The chaos test measures how often it happens.

## 5. History writer

- One batch `@KafkaListener` per topic (`events`, `deliveries`, `attempts`), group `history`, up to 500 records per batch.
- For each batch: collapse to one change per primary key (04-data-model §2) → one JDBC batch upsert (`reWriteBatchedInserts=true`) → commit the DB transaction → then the listener returns and Spring commits the offsets.
- A DB error re-throws, and `DefaultErrorHandler` retries the whole batch with backoff, without limit. History is never skipped; if Postgres is down, the backlog waits in Kafka (ADR-004).
- Records that can't be deserialized go to `hookline.poison` for inspection. Nothing else is ever skipped.
- The history writer doesn't use Kafka transactions: it commits to Postgres first, then commits offsets. A crash between the two writes the batch again, which the idempotent upserts absorb. It reads `deliveries` with `read_committed`, so rows never come from an aborted fan-out.
- Attempts are written with one statement per batch that also adds the new ones to `endpoint_stats_hourly` (04-data-model §2, ADR-012). Each outcome maps to succeeded, failed or skipped in `StatsClass` (an exhaustive switch, so a new outcome must be classified); `dead` counts the attempt whose `deliveryStatus` is `DEAD`.
- `AttemptMessage` with outcome `GONE` also sets `endpoints.status = 'disabled', disabled_reason = 'gone'`.

### Delivery status

```mermaid
stateDiagram-v2
    [*] --> pending: fan-out
    pending --> succeeded: 2xx
    pending --> retrying: failure / circuit open
    retrying --> retrying: failure / circuit open
    retrying --> succeeded: 2xx
    pending --> dead: 410 / endpoint disabled or deleted / blocked
    retrying --> dead: tier 5 failed / 410
    dead --> pending: replay
    succeeded --> pending: replay
```

## 6. Replay

- **One delivery** (`POST /v1/deliveries/{id}/replay`): allowed when the status is `succeeded` or `dead`, otherwise `409`. `api` reads the delivery and its event payload from Postgres and publishes a `DeliveryMessage` with `replayNo + 1`, `attemptNo = attempt_count + 1`, `tier` 0 to `hookline.deliveries`. Returns `202`.
- **Bulk** (`POST /v1/endpoints/{id}/replay?since=…`): pages through the endpoint's `dead` deliveries since `since` (index `deliveries_endpoint_status`), publishing each, up to 10,000 per call. Returns `202 {"replayed": n, "nextCursor": …}`.
- The `webhook-id` stays the same, which is correct: a dead delivery never reached the receiver, and a replayed success is an intentional re-send.
- Bulk replay pages by delivery id (the cursor), since delivery ids are not time-ordered; the `(endpoint_id, status, created_at)` index finds the rows. All messages of a call are sent, then awaited; if any fails the call returns `503` and the client repeats it.
- Not guarded against double submits: two replays before the history writer updates the row both publish the same `replayNo`. The copies share a `webhook-id` (the receiver drops one) and collapse into one row.

## 7. Code structure

Gradle multi-module:

| Module | Main packages / classes |
|---|---|
| `common` | `messages` (`EventMessage`, `DeliveryMessage`, `AttemptMessage`), `ids` (`Ids.deliveryId`, `Ids.eventIdForKey`), `signing` (`WebhookSigner`, `WebhookVerifier`), `ssrf` (`AddressPolicy`, `UrlValidator`), `topics` (topic names) |
| `api` | `auth` (`TenantAuthFilter`: API key or dashboard session; `TenantCache`; `Sessions`, `SessionController`), `ingest` (`EventController`, `IdempotencyService`, `EventPublisher`), `management` (apps, endpoints), `history` (`HistoryController`, `HistoryService`, `HistoryRepository`: events, deliveries, attempts; cursor pagination), `replay` (`ReplayService`), `stats` (`StatsController`, `StatsRepository`), `config` (… `DashboardConfig`, `DashboardHeadersFilter`: the dashboard at `/dashboard`) |
| `worker` | `fanout` (`FanoutListener`, `EndpointCache`); `delivery` (`DeliveryConsumerLoop`, `OffsetTracker`, `PartitionPauser`, `DeliveryProcessor`, `Gate` (Lua), `WebhookHttpClient`, `SafeDnsResolver`, `ResultClassifier`, `Router`, `RetrySchedule`); `history` (`HistoryListeners`, `BatchCollapser`, `HistoryRepository`, `StatsClass`) |
| `mock-receiver` | Modes by path: `/ok`, `/slow?ms=`, `/flaky?fail=`, `/down`, `/limit?rps=`, `/gone`. Verifies every signature; counts unique and duplicate `webhook-id`s in Redis |

The classes you should write or review line by line yourself: `OffsetTracker`, `DeliveryConsumerLoop`, `PartitionPauser`, the two Lua scripts, `Router`, `IdempotencyService`, `SafeDnsResolver`. Interviewers will ask about exactly these.

## 8. Configuration defaults

| Property | Default |
|---|---|
| `hookline.ingest.max-payload-bytes` | 65536 |
| `hookline.ingest.publish-timeout` | 5s |
| `hookline.idempotency.pending-ttl` / `done-ttl` | 60s / 24h |
| `hookline.retry.delays` | 30s, 5m, 30m, 2h, 5h |
| `hookline.retry.jitter-max` | 10% |
| `hookline.deferred.delay` | 5s |
| `hookline.http.connect-timeout` / `response-timeout` | 5s / 15s |
| Endpoint rate limit | `endpoints.rate_limit_per_sec`, default 50/s |
| `hookline.endpoint.burst-seconds` | 2 (bucket = 2 s of the endpoint's rate: 100 at 50/s) |
| `hookline.endpoint.inflight-cap` | 25 |
| `hookline.endpoint.lease-ttl` | 20s |
| `hookline.endpoint.max-gate-wait` | 1s (a longer token wait goes to `deferred`) |
| `hookline.circuit.failure-threshold` | 10 |
| `hookline.circuit.open-base` / `open-max` | 60s / 30m |
| `hookline.circuit.probe-timeout` | 20s |
| `hookline.worker.delivery.consumers` | 4 |
| `hookline.worker.delivery.window` | 1000 |
| `hookline.worker.shutdown-grace` | 20s |
| `hookline.cache.endpoint-refresh` | 30s |
| `hookline.ssrf.allowed-hosts` | (empty) |
