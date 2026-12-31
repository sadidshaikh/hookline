# Hookline

A multi-tenant webhook delivery platform. A tenant (say, a payment provider) sends each event to one API call;
Hookline delivers it to every matching endpoint of that tenant's customers. Deliveries are signed, retried for
hours, rate-limited and circuit-broken per endpoint, kept in a full history, and replayable. Nothing accepted is
lost, and this is checked, not assumed: every load test ends with a reconciliation that counts what went in
against what the receivers got.

Java 25 · Spring Boot 4 · Apache Kafka · PostgreSQL · Redis (Lua) · Micrometer, Prometheus, Grafana · k6 ·
React + TypeScript dashboard

![Demo: the dashboard, a failing endpoint retried and replayed, then a Kafka broker stopped under load with nothing lost](docs/demo/hookline-demo.gif)

95 s: sending an event and watching it delivered; an endpoint returning 503 (retries, then the circuit breaker
opens); fixing it and replaying the dead deliveries; then 100 events/s to 10,000 endpoints while one of three
Kafka brokers is stopped and started again, ending in the reconciliation (`LOST: 0`). Recorded on one laptop that
was running the whole stack and the browser, so the latencies in it are not benchmark numbers.
[MP4 version](docs/demo/hookline-demo.mp4).

## What it does

- **Ingest:** `POST /v1/apps/{app}/events` answers `202` once the event is safely in Kafka. An optional
  idempotency key makes re-sends return the original event id for 24 h.
- **Fan-out:** one delivery per active endpoint whose event-type filter matches.
- **Delivery:** HTTPS POST signed per [Standard Webhooks](https://www.standardwebhooks.com/) (HMAC-SHA256). Any
  2xx within 15 s is success.
- **Retries:** about 6 tries over about 8 hours, with exponential backoff and jitter, through five Kafka retry
  tiers. `429` honours `Retry-After`; `410 Gone` disables the endpoint. After the last try a delivery is dead and
  goes to a dead-letter topic.
- **Per-endpoint isolation**, shared across all worker instances through Redis: a rate limit (default 50/s), an
  in-flight cap (25), and a circuit breaker. A slow or broken endpoint cannot slow the others down.
- **History and replay:** list events, their deliveries and every attempt (status, latency, error, start of the
  response). Replay one delivery, or every dead delivery of an endpoint since a given time.
- **SSRF protection:** HTTPS only, no redirects, and a DNS resolver that refuses private, loopback and metadata
  addresses, used for the connection itself so DNS rebinding can't get around it.
- **Web dashboard** for the tenant, built into the api: applications, endpoints and their health, events,
  deliveries with every attempt, and every action (send a test event, replay, edit, disable). Sign-in is the
  tenant's API key, exchanged for an HttpOnly session cookie; the key never reaches browser storage.

<p>
  <img src="docs/screenshots/dashboard-overview.jpg" width="49%" alt="Dashboard overview: success rate, attempts per hour, endpoints failing most">
  <img src="docs/screenshots/dashboard-delivery.jpg" width="49%" alt="A dead delivery: two HTTP 503s, then attempts skipped while the circuit was open">
</p>

## Architecture

```mermaid
flowchart LR
    T["Tenant"] -->|"POST events<br/>manage, query, replay"| API["api"]
    API -->|"idempotency keys"| R[("Redis")]
    API -->|"config, history queries"| PG[("PostgreSQL")]
    API -->|"produce"| KE[["hookline.events"]]
    API -->|"replay"| KD

    KE --> FO["worker: fan-out"]
    FO -.->|"endpoint config (cached)"| PG
    FO -->|"one per endpoint"| KD[["hookline.deliveries"]]

    KD --> DW["worker: delivery"]
    DW <-->|"circuit, rate limit,<br/>in-flight cap"| R
    DW -->|"signed POST"| RCV["Receivers"]
    DW -->|"failed"| KR[["hookline.retry.1 … 5"]]
    KR -->|"when due"| DW
    DW -->|"gave up"| DLQ[["hookline.dlq"]]
    DW -->|"every attempt"| KA[["hookline.attempts"]]

    KE --> HW["worker: history writer"]
    KD --> HW
    KA --> HW
    HW -->|"batched upserts"| PG
```

Kafka is the source of truth for work in flight; PostgreSQL holds configuration and history, written in batches
off the hot path; Redis holds the shared per-endpoint state. Details:
[architecture](docs/03-architecture.md) · [low-level design](docs/04-low-level-design.md).

Design choices worth reading first:

- **A hand-written delivery consumer** ([04-LLD §4.3](docs/04-low-level-design.md)). Each poll fans out to virtual
  threads, so one slow endpoint must not hold up a partition's commits. An offset tracker commits only up to the
  lowest unfinished record, and a per-partition window pauses a partition that gets too far ahead.
- **Retry tiers as topics**, not a scheduler: a retry waits in `hookline.retry.N` until it is due, with the partition
  paused, so no database polling and no timers to lose on a crash.
- **One Lua script per decision** ([04-LLD §4.5](docs/04-low-level-design.md)): the circuit, the in-flight lease and
  the token bucket are checked and updated in one atomic Redis call, and a re-run of the same attempt repeats its
  answer instead of taking a second token or lease.
- **At-least-once, stated plainly:** a receiver can process a webhook whose `200` was lost, so receivers dedupe
  on `webhook-id`. [Failure modes](docs/05-failure-modes-and-security.md) lists what happens when each part fails.

## Measured so far

All from local runs on one laptop (Apple M2, everything on one machine), so **laptop, not headline**. Each run,
failed ones included, is in [BENCHMARKS.md](BENCHMARKS.md). Throughput and latency headline numbers need the cloud
benchmark (milestone M9), which has not been run yet.

| Scenario (50 events/s unless stated) | Events | Deliveries | Lost | Duplicates |
|---|---|---|---|---|
| Steady load, 100 events/s | 99,578 | 199,199 | **0** | 0 |
| Chaos: worker `kill -9`, Redis frozen 20 s, Postgres restarted | 14,997 | 29,850 | **0** | 70 (0.23%) |
| 10% of endpoints slow, down or hanging | 2,852 | 5,706 | **0** | 0 |
| Scale-out from 1 to 4 workers mid-run | 15,002 | 30,102 | **0** | 0 |
| 20% of endpoints down, then all 6,048 dead deliveries bulk-replayed | 14,944 | 29,945 | **0** | 0 |

"Lost" is computed by reconciliation ([docs/06 §4](docs/06-testing-and-load-testing.md)): events k6 got a `202` for
= events stored; expected deliveries = deliveries stored; none still open; deliveries marked succeeded = unique
webhooks the receiver accepted; zero bad signatures.

These runs found two real bugs, both fixed:

- **Duplicates from a shared connection pool:** 25 connections per host let endpoints that hang starve healthy
  endpoints on the same host, whose calls then hit their deadline after the receiver had already answered `200`.
  17.5% duplicates before the fix, 0 after.
- **Replays dying unsent:** in the fast-retry profile the circuit stayed open longer than the whole retry ladder.

## Run it locally

Needs Docker, [k6](https://k6.io/docs/get-started/installation/), Python 3, curl and openssl. Java 25 is downloaded
by Gradle if missing. Commands run from the repository root.

**1. Infrastructure** (Kafka, Postgres, Redis, Prometheus, Grafana, kafka-ui):

```bash
docker compose -f deploy/compose/compose.yaml up -d
```

If a port is taken, set it before `up` and keep it set for the services, e.g. `export HOOKLINE_POSTGRES_PORT=5433`
or `HOOKLINE_REDIS_PORT=6380` (Kafka stays on 9094).

**2. The three services**, each in its own terminal:

```bash
./gradlew :api:bootRun --args='--spring.profiles.active=local'
```

```bash
./gradlew :worker:bootRun --args='--spring.profiles.active=local,fast-retries'
```

```bash
./gradlew :mock-receiver:bootRun
```

`local` allows `http` and localhost endpoints; `fast-retries` shrinks the 8-hour retry ladder to about 40 s.
`mock-receiver` plays thousands of receivers: the path picks the behaviour (`/ok/1`, `/slow/1?ms=2000`,
`/down/1`, `/hang/1`, …) and it verifies every signature.

**3. Send one event by hand.** Create a tenant (prints its API key once) and keep the key in your shell:

```bash
scripts/create-tenant.sh PayFast
```

```bash
export KEY=hk_...   # the key printed above
```

```bash
curl -s -H "Authorization: Bearer $KEY" -H 'Content-Type: application/json' \
  -d '{"uid":"shoestore","name":"ShoeStore"}' localhost:8080/v1/apps
```

Create an endpoint on the receiver and hand its signing secret to the receiver (piped, never printed):

```bash
EP=$(curl -s -H "Authorization: Bearer $KEY" -H 'Content-Type: application/json' \
  -d '{"url":"http://localhost:8090/ok/1"}' localhost:8080/v1/apps/shoestore/endpoints)
python3 -c 'import json,sys; print(json.load(sys.stdin)["secret"])' <<<"$EP" | scripts/register-receiver-secret.sh 1
```

Send an event, then look at its deliveries:

```bash
EVENT=$(curl -s -H "Authorization: Bearer $KEY" -H 'Content-Type: application/json' \
  -d '{"eventType":"payment.succeeded","payload":{"orderId":"o-1","amountCents":4999}}' \
  localhost:8080/v1/apps/shoestore/events | python3 -c 'import json,sys; print(json.load(sys.stdin)["eventId"])')
curl -s -H "Authorization: Bearer $KEY" localhost:8080/v1/events/$EVENT/deliveries
```

The delivery shows `"status":"succeeded"`, and `curl -s localhost:8090/stats` shows the receiver's count. Point an
endpoint at `/down/2` instead to watch retries and the circuit breaker, then replay it. The full API is in
[openapi.yaml](docs/api/openapi.yaml).

**4. The dashboard.** Open [localhost:8080/dashboard](http://localhost:8080/dashboard) and sign in with the same
key. The overview shows the delivery above; Applications → ShoeStore → Events → the event shows it `succeeded`.
Everything from step 3 can be done there too: create an application, add an endpoint (its secret is shown once:
pipe it to `scripts/register-receiver-secret.sh` as above), send a test event, watch the attempts, replay.
`./gradlew build` builds it into the api jar (Node is downloaded by Gradle); `-PskipDashboard` skips it. To work on
it: `cd dashboard && npm run dev` (port 5173, calls the api on 8080).

<p>
  <img src="docs/screenshots/dashboard-endpoint.jpg" width="49%" alt="An endpoint's page: settings, 24-hour health and chart">
  <img src="docs/screenshots/dashboard-overview-dark.jpg" width="49%" alt="The overview in the dark theme">
</p>

**5. A small load test with zero-loss check** (S2 at 50 events/s, 3,000 events, about 2 minutes):

```bash
loadtest/seed.sh
```

```bash
RATE=50 EVENTS=3000 WARMUP=10 loadtest/run.sh s2
```

`seed.sh` creates a separate load-test tenant with 5,000 apps and about 10,000 endpoints (its key goes to
`loadtest/.run/`, never printed). `run.sh` runs k6, waits for every delivery to finish, then prints the
reconciliation, ending in `LOST: 0`; that line is the result. k6's own latency thresholds (p99 < 50 ms, nothing
dropped) are set for the benchmark machines and usually show ✗ on a laptop. The other scenarios (noisy neighbours, chaos, scale-out, outage and replay)
are in [loadtest/README.md](loadtest/README.md).

While it runs: Grafana at [localhost:3000](http://localhost:3000) (folder Hookline), alerts at
[localhost:9090/alerts](http://localhost:9090/alerts), Kafka at [localhost:8088](http://localhost:8088).

**Tests:** `./gradlew build` runs unit tests and Testcontainers integration tests against real Kafka, Postgres and
Redis (Docker needed).

## Repository

| | |
|---|---|
| `common` | event and delivery messages, ids, Standard Webhooks signing, SSRF checks, topic names |
| `api` | management, ingest, history and replay API; owns the database schema (Flyway) |
| `worker` | fan-out, delivery engine, retry tiers, history writer |
| `mock-receiver` | fake receivers for tests and load tests |
| `dashboard` | the web dashboard (React, TypeScript, Vite); served by the api at `/dashboard` |
| `deploy/compose` | local stack; `compose.cluster.yaml` adds 3 Kafka brokers |
| `loadtest` | seed, k6 scenarios S1–S6, reconciliation |
| `docs` | the design, written before the code and kept in step with it |

## Design documents

[Requirements](docs/01-requirements.md) · [Capacity](docs/02-capacity.md) ·
[Architecture](docs/03-architecture.md) · [Data model](docs/04-data-model.md) ·
[Low-level design](docs/04-low-level-design.md) · [API](docs/api/openapi.yaml) ·
[Failure modes and security](docs/05-failure-modes-and-security.md) ·
[Testing and load testing](docs/06-testing-and-load-testing.md) · [Dashboard](docs/08-dashboard.md) ·
[Decisions (ADRs)](docs/DECISIONS.md) ·
[Backlog](docs/07-backlog.md)

## Status

Milestones M0–M8 are done: every must-have requirement is built, tested and load-tested locally. The web
dashboard (M11) is done. Not done yet:
the cloud benchmark (M9), a demo recording, and two could-haves (signing-secret rotation, auto-disabling an
endpoint that has failed for days).
