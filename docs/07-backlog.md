# 07 — Build backlog

| | |
|---|---|
| Status | Accepted |
| Author | Sadid Shaikh |
| Date | 2026-12-20 |

The build, in order. Each milestone ends with something that runs and a check that proves it. Don't start a milestone until the previous one's check passes. Size: **S** ≈ an evening, **M** ≈ a day, **L** ≈ a weekend.

**Who writes what.** Boilerplate, config, infrastructure files and mock services can be scaffolded with help. The parts marked ★ are the core of the project: write them yourself, or review every line, because interviewers will ask about exactly these.

## M0 — Repository and infrastructure (M)

- [x] `git init`; `.gitignore`; commit `docs/`
- [x] Gradle multi-module (Kotlin DSL): `common`, `api`, `worker`, `mock-receiver`; Java 25; Spring Boot 4.x
- [x] `deploy/compose/`: Kafka (3 brokers, KRaft) plus a 1-broker dev profile, Postgres, Redis, kafka-ui, Prometheus, Grafana
- [x] Topic creation script with the partitions and settings from 02 and 04-LLD §4.1
- [x] Flyway `V1__baseline.sql` from 04-data-model
- [x] GitHub Actions: build and test on every push (workflow written; first run happens on the first push)
- [x] `CLAUDE.md` (project rules for coding sessions), `README.md` stub, empty `BENCHMARKS.md`

**Done when:** `docker compose up` starts everything and `./gradlew build` passes in CI.

## M1 — Shared code: `common` (M)

- [x] Message records (`EventMessage`, `DeliveryMessage`, `AttemptMessage`) with JSON serde
- [x] `Ids` (UUIDv7, name-based IDs)
- [x] `WebhookSigner`, `WebhookVerifier` (constant-time compare)
- [x] ★ `AddressPolicy`, `UrlValidator` (SSRF ranges)

**Done when:** unit tests for signing (spec examples), IDs and address checks pass.

_Status: done. 162 unit tests in `common` pass, including the Standard Webhooks spec vector, pinned UUIDv5 values and both edges of every blocked address range._

## M2 — Management API (M)

- [x] Tenant seed script (API key → SHA-256 hash)
- [x] `ApiKeyFilter` + tenant cache; problem+json errors; cursor pagination
- [x] Applications: create, get, list
- [x] Endpoints: create (SSRF check, secret generated and shown once), get, list, update, delete

**Done when:** you can create an app and an endpoint with curl, and cross-tenant calls return 404.

_Status: done and checked with curl against the local stack (two tenants; cross-tenant get, update, delete and list all 404; SSRF refused on create and update; secret shown only at creation; Postgres outage gives 503 for unknown keys). Automated tests for M2 not written yet._

## M3 — Ingest (M)

- [x] Validation (event type pattern, 64 KB limit)
- [x] ★ `IdempotencyService` (pending → done, compare-and-delete on failure, key-derived event ID)
- [x] `EventPublisher` with durable producer settings; 202 / 200 / 409 / 422 / 503

**Done when:** every idempotency case in 06 §1 passes, including "Kafka down → 503 and key removed".

_Status: done and checked by hand against the local stack: new key 202; repeat 200 with the same id; other body 422; 20 concurrent requests → one 202, the rest 409/200, one copy in Kafka; Kafka down → 503 in ≤5 s, key removed, retry 202 with the same id; Redis down → fail open in ~10 ms. Automated tests not written yet._

## M4 — Fan-out and history writer, part 1 (M)

- [x] `EndpointCache` (stale-on-error refresh)
- [x] `FanoutListener` in a Kafka transaction
- [x] History writer for `events` and `deliveries` (batch upsert, collapse, precedence rule)

Status: done. 23,000 events fanned out to 23,000 deliveries with matching rows. With Postgres stopped mid-batch, the aborted transaction's deliveries were never visible, and exactly 200 of 200 became visible after recovery (04-LLD §3).

**Done when:** sending an event creates `events` and `deliveries` rows, and an aborted fan-out transaction leaves no visible deliveries.

## M5 — Happy path end to end (L)

- [x] ★ `DeliveryConsumerLoop`, ★ `OffsetTracker` (main topic only for now)
- [x] `WebhookHttpClient` with ★ `SafeDnsResolver`, the 15 s total deadline, 1 KB read limit
- [x] Signing on send; `ResultClassifier`; publishing `AttemptMessage`
- [x] History writer for `attempts`
- [x] `mock-receiver` `/ok` mode with signature check and `webhook-id` counting

Status: done. One curl → verified signed POST → `succeeded` row. 3,000 events with a graceful worker restart midway: 3,000 unique at the receiver, 0 duplicates, 0 bad signatures. Also seen: 401 → `CLIENT_ERROR`, connection refused → `NETWORK_ERROR`, a URL rebound to 127.0.0.1 → `BLOCKED` / dead `ssrf_blocked` with nothing sent. ★ `PartitionPauser` was written here (the window needs it); its due-time use comes in M6. Failed tries are recorded as `retrying` but not yet routed to a retry tier (M6, `Router`). Fixed on the way: the endpoint caches could serve hour-old lists on quiet apps (04-LLD §3).

**Done when:** one curl to ingest produces a verified signed POST at `mock-receiver` and a `succeeded` delivery row.

## M6 — Reliability (L, the core of the project)

- [x] ★ Retry tiers: due-time gate with pause/resume (`PartitionPauser`), `RetrySchedule`, jitter, fast mode
- [x] `hookline.deferred`, DLQ, dead reasons
- [x] ★ Gate and result Lua scripts: circuit breaker, in-flight leases, token bucket
- [x] 429 and 410 handling; endpoint auto-disable on 410
- [x] ★ Rebalance handling and graceful shutdown
- [x] Replay: single and bulk
- [x] Redis-down and Postgres-down behaviour from 05
- [x] All `mock-receiver` modes

Status: built and checked by hand on the local stack in fast mode (`local,fast-retries`), one endpoint per receiver mode. Every classification row was seen in Postgres except `INTERNAL_ERROR` (needs a real bug; the code path is the M5 one): 2xx; 410 → dead `gone` + endpoint disabled; 429 → one tier up per round, all delivered; 401 → `CLIENT_ERROR` ×6 → dead `exhausted`; 503 ×6 → `exhausted`; hang → `TIMEOUT` at 15.0 s ×6; connection refused → `NETWORK_ERROR`; endpoint disabled / deleted at delivery time (via replay) → dead. Gaps between tries never shorter than the tier delay. Circuit: opened at exactly the 10th failure, later tries `SKIPPED_CIRCUIT_OPEN` without a call, one half-open probe closed it. Bulkhead: 40 events to a 3 s endpoint never had more than 25 in flight; 30 deferrals; all 40 delivered with one attempt each. Replay: 202 / 409 / 404, bulk of 12 all delivered. Redis frozen → no calls, then all delivered; Postgres stopped → delivered from caches, history caught up. SIGTERM with calls in flight → stopped in 15 s, 0 duplicates after restart. Automated: `DeliveryRulesIntegrationTest` has one test per classification row (13, `INTERNAL_ERROR` included, via a spied HTTP client), running the whole worker against Kafka, Postgres and Redis in Testcontainers; `GateScriptIntegrationTest` walks both Lua scripts (11 tests: threshold, reset, neutral, one probe, doubling, dead probe, stragglers, leases, expiry, bucket). Both fail when the 429 tier rule or the circuit threshold is broken on purpose.

**Done when:** every row of the classification table (04-LLD §4.6) has a passing integration test.

## M7 — Observability (M)

- [x] Micrometer metrics: ingest timer, delivery outcomes by type, end-to-end latency, open circuits, DLQ rate, gate errors
- [x] Kafka lag and lag age (kafka-exporter)
- [x] One Grafana dashboard (committed as JSON); alert rules from 05 §2
- [x] JSON logs with `eventId`, `deliveryId`, `endpointId`; no payloads or secrets

**Done when:** the dashboard shows a live run end to end.

**Status: done.** Metrics, alert rules and logs are described in 05 §2.1. Checked on a live run (api, worker with `fast-retries`, mock-receiver; 20 events/s for 4 min to five endpoints: ok, slow, flaky, down, gone):
- every dashboard panel showed data; all 10 alert rules loaded, and `RedisDown`, `IngestSlow` and `DeadDeliveriesSpiking` went pending or firing when they should;
- kafka-exporter v1.9.0 works with Kafka 4.3 (after start-up); JSON log lines carry the three ids;
- the run found a lease leak in `gate.lua` when Redis replies time out (04 §4.5, "Fix found in M7"). Fixed, with three tests in `GateScriptIntegrationTest` for a re-run of the same attempt (at the cap, token bucket, probe); each fails without the fix. All 27 worker integration tests pass.

The laptop was heavily loaded by other programs during the run (load average 100–230 on 8 cores), so its latencies are not benchmark numbers; those come from M8 runs recorded in `BENCHMARKS.md`.

## M7b — History read API, FR-13 (S)

Missed when the backlog was written: FR-13 is a Must and its four `GET` routes are in `api/openapi.yaml`, but no milestone built them. Found while reviewing the project status after M7.

- [x] `GET /v1/apps/{appUid}/events`: newest first, filters `eventType`, `after`, `before`; cursor paging
- [x] `GET /v1/events/{eventId}` (with payload) and `GET /v1/events/{eventId}/deliveries`
- [x] `GET /v1/deliveries/{deliveryId}` and `GET /v1/deliveries/{deliveryId}/attempts`
- [x] Every query scoped to the caller's tenant; another tenant's id is `404`

**Done when:** a failed delivery from a live run can be traced through the API: event → its deliveries → each attempt's status code, latency and error.

**Status: done.** Package `api/.../history`. Checked by hand on the local stack (worker in `fast-retries`), app with an `ok` and a `down` endpoint, 5 events (one with an idempotency key):
- list newest first; paging by 2 returned exactly the full list in the same order, the key-derived event id included (data model doc, "Event paging"); `eventType`, `after` (inclusive) and `before` filters right;
- event returned with its payload as JSON, unicode and escapes intact;
- the `down` delivery traced: 2 × `SERVER_ERROR` 503, then the circuit opened and 4 × `SKIPPED_CIRCUIT_OPEN`, dead `exhausted`. Its "last" status code is null because the last try made no call; each attempt's `outcome` says why;
- another tenant gets 404 on every route; bad cursor, bad date, `limit` 0 or 201 → 400; no key → 401; an event that matched no endpoint → `{"data": []}`.

History is written by the worker a moment after ingest, so a just-sent event can be 404 for that moment (the API reads only Postgres).

## M8 — Local load testing (M)

- [x] Seed script (5,000 apps, ~10,000 endpoints, secrets into the receiver's Redis)
- [x] k6 scripts for S1–S6; `reconcile.sql` and checks R1–R5
- [x] Run every scenario at a low rate on the laptop; fix what breaks
- [x] First `BENCHMARKS.md` entries (marked "laptop, not headline")

**Done when:** a 100,000-event S2 on the laptop reconciles with 0 lost.

**Status: done.** The S2 run aimed at 100,000 events: 99,578 were sent and accepted (k6 dropped 423 on the client), and all 199,199 deliveries reconciled with 0 lost and 0 duplicates. S3–S6 also reconcile with 0 lost. Fixed on the way: per-route connection limit starving endpoints on a shared host (duplicates in S3), the `fast-retries` circuit outlasting its retry ladder (S6 replays dying unsent), and several script bugs (`BENCHMARKS.md` has each run, failed ones included). Not measured on the laptop: max throughput (S1 failed its first step, 50/s, twice: the laptop's noise floor, Redis stalls in a CPU-starved Docker VM, is above its p99 limit) and end-to-end p99 per run; both come from M9.

## M9 — Cloud benchmark (M)

- [ ] Machine setup script; per-machine compose files
- [ ] Run S1 → S6; optimisation loop on the top bottlenecks
- [ ] Record everything in `BENCHMARKS.md` with screenshots; delete machines the same day

**Done when:** the 1M run (S2) and the chaos run (S4) both reconcile with 0 lost on the benchmark environment.

## M10 — Polish (S)

- [x] README: what it is, architecture diagram, how to run, ~~headline numbers~~ laptop numbers for now (headline numbers wait for M9), links to docs
- [x] A 2-minute demo GIF or video: load running, broker killed, numbers holding (`docs/demo/`, 95 s: dashboard, retries and circuit, replay, then S2 at 100/s on the 3-broker stack with `kafka-2` stopped and restarted; 12,414 events, 24,831 deliveries, `LOST: 0`; k6 timed out on 283 sends while the broker was down, all stored by the API)
- [ ] Rewrite the resume bullets using only measured numbers

**Done when:** someone else can clone the repo and reproduce a small S2 from the README.

## M11 — Dashboard (L in total)

The plan, pages and API additions are in [08 — Dashboard](08-dashboard.md); decisions in ADR-010, 011, 012.

### M11a — Sessions (M)
- [x] `dashboard_sessions` migration; `POST`, `GET`, `DELETE /v1/session`; openapi
- [x] Authentication filter accepts a `Bearer` key or the session cookie; CSRF header on changing requests
- [x] Expired-session cleanup job; failed sign-in metric

**Done when:** sign-in with curl gets a cookie that works on `GET /v1/apps`; a `POST` without the header gets `403`; sign-out ends the session; an expired session gets `401`.

**Status: done.** Checked by hand against a running api: sign-in needs the header (403 without), unknown key 401, cookie `HttpOnly; SameSite=Strict`, 8 h, `Secure` outside `local`; cookie works on reads; a cookie `POST` without the header gets 403, with it 201; a Bearer key wins over a cookie and machine calls are unchanged; sign-out clears the cookie and the old cookie gets 401; a session expired in the database gets 401 once the 30 s cache lapses; only the SHA-256 is stored; the cleanup job deleted the expired row. The api module has no automated tests yet.

### M11b — Read routes for the UI (M)
- [x] `GET /v1/endpoints/{id}/deliveries` (status filter, keyset paging) and its index
- [x] `endpoint_stats_hourly`, written by the history writer from inserted rows only
- [x] `GET /v1/endpoints/{id}/stats`, `GET /v1/stats`; openapi

**Done when:** stats after an S2 match the attempts table exactly, and re-processing a history batch leaves them unchanged.

**Status: done.** S2 at 50/s, 3,002 events with the `noisy` endpoints (fast retries): the rollup matched a count of the raw rows on all 999 endpoint-hours (5,561 succeeded, 1,054 failed, 1,334 skipped, 398 dead). The `history` group was then rewound on `hookline.attempts` to the run's start and all 7,949 attempt records were processed again: every counter unchanged. Routes checked with curl: 24 hourly entries with zeros, `hours` 1–168, the 5 most-failing endpoints, status filter, paging two at a time with no repeats, 400 for a bad status or cursor, 404 for another tenant's endpoint. `EXPLAIN`: the unfiltered list scans `deliveries_endpoint_time`.

### M11c — Dashboard skeleton (M)
- [x] `dashboard/`: Vite, React, TypeScript, generated API client, layout, sign-in, sign-out, guard
- [x] Gradle builds it into the api jar; the api serves `/dashboard` with security headers; `-PskipDashboard`

**Done when:** after `./gradlew build`, the api serves the dashboard; sign in, reload any page, sign out.

**Status: done.** Checked against the built jar (`java -jar`) in a browser: a deep link (`/dashboard/apps/demo?tab=events`) sends a signed-out user to sign-in and back after it; the tenant name shows in the header; reloading another page (`/dashboard/deliveries/…`) stays signed in; sign-out returns to sign-in and guarded pages redirect again; a wrong key shows a plain message. After sign-in, nothing in `localStorage`/`sessionStorage`, the cookie is invisible to scripts, no CSP violations. With curl: CSP, `X-Frame-Options`, `Referrer-Policy`, `nosniff` on dashboard responses; hashed assets cached a year, `index.html` `no-cache`; a missing `.js` is 404, not HTML. Pages other than sign-in are placeholders until M11d/M11e. The "401 mid-session" path is wired but no page calls the API yet, so it is unexercised.

### M11d — Pages (L)
- [x] Applications, application, endpoint (with deliveries), events, event, delivery (attempt timeline)
- [x] Dialogs: create application, add endpoint (secret shown once), edit endpoint, send test event, replay, bulk replay

**Done when:** every API action can be done from the browser: create an app and an endpoint, send a test event, see it delivered, break the endpoint, watch retries and the circuit, replay one delivery, bulk-replay the rest.

**Status: done.** Walked in a browser against the built jar, worker on `fast-retries`, mock receiver: created ShoeStore (uid suggested from the name) and an endpoint (a missing scheme caught by the form, a private address rejected by the API's SSRF check on the URL field; the secret dialog can't be dismissed until "I've stored it"); sent a test event and watched its delivery live (first delivery died with 401 because the receiver lacked the secret; replaying it succeeded as "Replay 1"); broke the endpoint (`/down`), 5 more events retried and then showed `skipped circuit open` attempts and went dead; fixed the URL and bulk-replayed: all 5 succeeded. Also: disable/enable, events filter from the URL, the Dead filter from the URL, delete with typed confirmation, an event whose endpoint was deleted, a session ended in the database mid-page (the page went to sign-in with `next` set), the session surviving an api restart. No CSP violations. The first test event was sent from the browser; the 5 for the broken endpoint were sent with curl, to get enough failures for the circuit quickly.

### M11e — Overview and finish (S)
- [x] Overview page and health charts; empty, loading and error states; dark theme
- [x] README section with screenshots

**Done when:** someone new can follow the README to a signed-in dashboard showing a delivered test event.

**Status: done.** Followed the README from a stopped stack with its own commands on the default ports: infrastructure, the three services (`bootRun`, which builds the dashboard), `create-tenant.sh`, the app, endpoint, secret and event from step 3: the delivery `succeeded` on the first attempt. Signed in to the dashboard with that key: the overview showed it, with tiles matching `GET /v1/stats`. Then added a `/down/2` endpoint: the overview, the endpoint chart and the delivery timeline (503s, then skipped while the circuit was open) are the README's screenshots. Also checked: the 7-day window from the URL, light and dark themes, the chart tooltip, the empty overview of a new tenant, no CSP violations. Found on the way: the services did not read `HOOKLINE_POSTGRES_PORT`, so the README's "port taken" advice failed for Postgres; they read it now.

## Later (only after M10)

Kubernetes + autoscaling on lag (KEDA) · benchmark against Confluent Parallel Consumer · signing-secret rotation · secret encryption at rest · per-tenant quotas · OpenTelemetry tracing.
