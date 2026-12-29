# 06 — Testing and load testing

| | |
|---|---|
| Status | Accepted |
| Author | Sadid Shaikh |
| Date | 2026-12-20 |
| Related | [01 — Requirements](01-requirements.md) · [02 — Capacity](02-capacity.md) · [04 — Low-level design](04-low-level-design.md) · [05 — Failure modes](05-failure-modes-and-security.md) |

How we prove Hookline works: correctness tests first, then load and chaos tests whose numbers go on the resume.

## 1. Test layers

### Unit tests (no containers, milliseconds)

| Area | What is checked |
|---|---|
| `WebhookSigner` / `WebhookVerifier` | Matches the Standard Webhooks spec's published examples; rejects a wrong secret, a changed body, a timestamp older than 5 minutes |
| `Ids` | Same inputs → same `deliveryId` / key-derived `eventId`; different inputs → different IDs |
| `AddressPolicy` | Every blocked range in 04-LLD §4.8, IPv4-mapped IPv6, public addresses allowed, allow-list honoured |
| `RetrySchedule` | Next tier per outcome; 429 picks the smallest tier ≥ `Retry-After`; jitter stays within 0–10%; fast mode |
| `ResultClassifier` | Every row of 04-LLD §4.6 |
| `OffsetTracker` | Committable offset with out-of-order completion; window pause and resume thresholds; revoke clears state |
| `BatchCollapser` | Precedence key: late "pending" loses, success sticks within a replay cycle, a replay wins |
| Cursor pagination | Encode/decode round-trip; tampered cursor rejected |

### Integration tests (Testcontainers: real Kafka, Postgres, Redis)

| Area | What is checked |
|---|---|
| Gate Lua script | Circuit closed → open after 10 failures → half-open with exactly one probe → closed / re-opened with doubled time; expired lease frees a slot; token refill rate and burst |
| Ingest idempotency | New key → 202; repeat → 200 with the same ID; different body → 422; concurrent same key → 409; Kafka unavailable → 503 **and the key is removed**, so the client's retry succeeds |
| Fan-out | Matching by event type; an aborted transaction leaves no visible deliveries |
| Delivery rules | **One test per row** of the classification table (04-LLD §4.6), e.g. "503, 503, then 200 → 3 attempts, status succeeded" |
| Retry timing | In fast mode, a delivery to a down endpoint visits every tier in order, never early, then lands in the DLQ |
| History writer | Attempt arriving before its delivery; duplicate messages; success not overwritten by a later failure; replay resets to pending |
| API | Responses validated against `openapi.yaml`; **every endpoint called with another tenant's key returns 404** |
| SSRF | Registration rejects internal URLs; a test DNS resolver that answers "public, then 127.0.0.1" is blocked at connect time |
| Shutdown | SIGTERM during in-flight calls: they finish, offsets commit, nothing is re-sent |

### End-to-end (Docker Compose, the whole stack)

Seed a small data set, send 1,000 events through the real `api`, wait, run the reconciliation (§4). Runs in CI.

## 2. `mock-receiver`

One service plays thousands of merchants. The URL path picks the behaviour:

| Path | Behaviour |
|---|---|
| `/ok/{n}` | 200 after 5–20 ms |
| `/slow/{n}?ms=2000` | 200 after the given delay |
| `/flaky/{n}?fail=0.3` | 500 at the given rate, else 200 |
| `/down/{n}` | Always 503 |
| `/hang/{n}` | Never answers (tests the 15 s deadline) |
| `/limit/{n}?rps=5` | 429 with `Retry-After` above the given rate |
| `/gone/{n}` | 410 |
| (a port with nothing listening) | Connection refused |

For every request it:

1. Looks up the endpoint's secret (the seed script stores them in the receiver's own Redis) and **verifies the signature**. Failures are counted.
2. Records the `webhook-id` **when it answers 2xx** (the receiver accepted the webhook): `SADD` returns 1 for new, 0 for duplicate. Counters: `unique`, `duplicate`, `bad_signature`. So `duplicate` counts re-deliveries of something already accepted; retries after a 5xx are not duplicates. Each response also bumps a `<mode>.<status>` counter (e.g. `flaky.500`).
3. (M8) Records **end-to-end latency per mode**: receive time minus the event's `timestamp` in the body. This is how NFR-4 is measured: healthy (`/ok`) latency is compared between runs with and without broken endpoints.

It uses its own Redis, so receiver bookkeeping doesn't load Hookline's Redis. Locally that is database 1 of the compose Redis; the benchmark gives it a separate Redis server.

Keys: `mr:secret:<n>` (secret of receiver `n`; `scripts/register-receiver-secret.sh <n>` reads it from stdin), `mr:ids` (seen `webhook-id`s), `mr:count:{unique,duplicate,bad_signature}`. `GET /stats` returns the counters and `DELETE /stats` clears ids and counters before a run. A request that fails verification gets `401`.

## 3. Load-test scenarios

**Setup for every run:** seed 5,000 apps and ~10,000 endpoints (1–3 per app, average 2), mostly `/ok`. k6 sends events at a fixed arrival rate (k6's open model, `constant-arrival-rate`). Open model means k6 keeps sending on schedule even when Hookline slows down, so slowness shows up in the numbers instead of being hidden (the "coordinated omission" problem). The first 2 minutes of each run are warm-up and excluded.

| # | Scenario | Setup | What is recorded | Proves |
|---|---|---|---|---|
| S1 | Max throughput | Ramp the arrival rate until ingest p99 > 100 ms or errors > 0.1% | Max sustainable events/s; p50/p95/p99; which component saturated first | Capacity, bottleneck |
| S2 | **The 1M run** | Constant rate at ~70% of S1's max until 1,000,000 events; all receivers healthy | Duration; ingest p99; end-to-end p99; lag curve; CPU per component; reconciliation | NFR-1, 2, 3, 5 |
| S3 | Noisy neighbour | S2, with 10% of endpoints on `/slow?ms=2000`, `/down` or `/hang` | Healthy end-to-end p99 vs S2 | NFR-4 (isolation) |
| S4 | Chaos | During S2: kill a Kafka broker, hard-kill one worker, restart Redis, restart Postgres | **Lost (must be 0)**; duplicate rate; recovery time per fault | NFR-1 |
| S5 | Burst and scale-out | Ingest at full rate with 1 worker until lag builds, then scale to 2 and 4 workers | Peak lag; drain time; delivery throughput at 1, 2, 4 workers | NFR-6 |
| S6 | Outage recovery | Fast-retry mode; 20% of endpoints down for 15 min, then healthy; then bulk-replay anything dead | Every delivery ends succeeded; replay works | FR-9, FR-12 |

On the laptop every scenario runs at a low rate to check the scripts work. Headline numbers come only from the benchmark environment.

How the scripts run them (M8; usage in [`loadtest/README.md`](../loadtest/README.md)):

- **S1 judges each step on its own requests.** k6 evaluates a threshold over every sample since the run started, so a single p99 threshold trips only once the slow step drags the whole run's p99 over it, a step or more late. Each request is tagged with its step, and each step has its own p99 and error-rate thresholds, checked from 30 s into the step.
- **Every run starts with clean endpoint state.** `run.sh` deletes the circuit, in-flight and rate-limit keys of the load-test tenant's endpoints first. Without that, circuits that S3 opened on purpose were still open in the next S4 and killed deliveries there.
- **S3 and S6 use the `fast-retries` profile**, whose circuit timing shrinks with its retry ladder (04-LLD §4.1).
- **Local differences:** Redis is frozen for 20 s instead of restarted (the receiver's ledger shares that Redis locally and keeps nothing on disk); the broker kill needs the 3-broker compose; the Mac is kept awake for the run (`caffeinate`), since a sleeping laptop stalls requests for minutes.

## 4. Proving zero loss (reconciliation)

After the backlog drains, `loadtest/reconcile.sql` plus the receiver's counters check:

| # | Check | Must hold |
|---|---|---|
| R1 | Events k6 got a `202`/`200` for (k6 counter) | = rows in `events` |
| R2 | Expected deliveries (each event × its matching endpoints, computed from the seed) | = rows in `deliveries` |
| R3 | Deliveries still `pending` or `retrying` | = 0 |
| R4 | Deliveries `succeeded` | = receiver's `unique` count |
| R5 | Receiver `bad_signature` | = 0 |

**Lost** = shortfall in R1 + R2 + R4. **Duplicate rate** = receiver `duplicate` ÷ `unique`. Both go into `BENCHMARKS.md` for every run.

**Late deliveries.** The receiver can count more than Hookline's `succeeded`: when a call hits the 15 s deadline after the receiver already accepted it, the webhook arrived but Hookline records a failure, and if the retries also fail the delivery ends dead. When dead deliveries cover the difference, R4 reports them as late, not as a mismatch. They are not lost, and they are reported separately (seen in M8's first S4: the Redis freeze also froze the local receiver).

## 5. Benchmark environment

The four-machine layout from [02, section 7](02-capacity.md#7-benchmark-topology): `infra`, `app`, `load`, `receivers`, on one private network, each running Docker Compose.

- **Provider:** whichever is cheapest per hour for dedicated-CPU machines when we book (for example Hetzner Cloud or AWS spot instances). Prices are checked at booking time, not assumed.
- **Plan:** about 4 hours total. Rehearse everything on the laptop first, script machine setup, run S1 → S6, copy results and dashboard screenshots off, then **delete the machines the same day**.
- **Expected cost:** small (a few machines for a few hours); confirmed before booking.

## 6. Making the numbers trustworthy

- Record with every run: machine types, versions, config, git commit, data set.
- Load generator and receivers never share a machine with Hookline.
- Report percentiles, never averages alone.
- Log failed and bad runs too.
- **Optimisation loop:** run S1 → find the bottleneck (Grafana + JDK Flight Recorder or async-profiler) → change one thing → re-run → record before/after. Likely candidates: JDBC batch size, producer `linger.ms` and compression, connection pool sizes, partition counts, the window size.

### `BENCHMARKS.md` entry template

```markdown
## <date> — <scenario> — <one-line result>
- Commit: <sha> · Environment: <machines> · Config changes: <…>
- Rate: <events/s> for <duration> · Events: <n>
- Ingest p50/p95/p99: <…> ms · End-to-end p99 (healthy): <…> ms
- Lost: <n> · Duplicates: <n> (<rate>%) · Bad signatures: <n>
- Bottleneck observed: <…>
- Screenshots: <links>
- Notes / what to change next: <…>
```
