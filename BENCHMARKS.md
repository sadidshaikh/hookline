# Benchmarks

Each run is recorded here using the template in
[docs/06-testing-and-load-testing.md](docs/06-testing-and-load-testing.md), with its environment, scenario and raw
results. Failed and bad runs are recorded too.

**Headline numbers: none yet.** They come from the cloud benchmark (M9). Everything below is **laptop, not
headline**: it checks that the scripts work and that nothing is lost, and the latency figures mostly show how busy
the laptop was.

## Laptop environment (all M8 runs)

- **Machine:** MacBook, Apple M2, 8 cores, 16 GB; macOS 26.5.2. Docker Desktop VM: 8 CPUs, 7.7 GB.
- **Everything on one machine:** k6 1.2.2, mock-receiver, api, one worker (4 consumer loops), and the compose stack
  (1 Kafka broker, Postgres, Redis). Docs/06 §6 says load generator and receivers never share a machine with
  Hookline; here they do, which is one reason these are not headline numbers.
- **Other load on the machine:** IDE, browser and other apps; load average between 6 and 135 across the runs.
  Redis's slow log showed single `ZADD` calls taking 12 ms: the Docker VM was short of CPU at times.
- **Data set:** `loadtest/seed.sh`: 5,000 apps, 10,001 endpoints on the receiver's `/ok`, ~2 endpoints per event.
- **Config:** defaults, except worker profile `fast-retries` (retry ladder 1, 2, 5, 10, 20 s) for all runs from
  S3 on. Rate 50 events/s unless stated.
- **Commit:** the M8 commit (on top of `c844431`); code changes made during M8 are listed with the run that
  found them.
- **Not measured:** end-to-end p99 per run (the receiver's latency timer is not reset between runs, and Prometheus
  did not scrape the ports used here), and CPU per component.

Ingest latencies are k6's, for the run's main phase (warm-up excluded where the scenario has one).

## 2026-12-29 — S2, 100k — 0 lost; ingest p99 missed its target

- Rate: 100 events/s, 2 min warm-up + main phase · Events: **99,578 accepted** of 100,000 planned (k6 dropped 423
  on the client when responses slowed and it ran out of VUs; those were never sent, so they are not lost)
- Ingest p50/p95/p99: 32 / 288 / 1,102 ms (max 3.7 s) · errors 0 of 87,594 · thresholds failed: p99 < 50 ms,
  dropped = 0
- Deliveries: 199,199, all succeeded; the last finished within 5 s of k6 stopping
- **Lost: 0** · Duplicates: 0 · Bad signatures: 0 · Dead: 0
- Bottleneck observed: the laptop. Load average went from 12 to 70 mid-run; the api logged 369 Redis timeouts
  (idempotency checks skipped, fail-open by design), which is where the p99 tail comes from.
- **This is M8's done condition** (a 100,000-event S2 that reconciles with 0 lost).

## 2026-12-29 — S1, ramp from 50/s — not measurable on the laptop (2 runs)

- Run 1 (no warm-up): stopped in its first step, 50/s, after 30 s. p50/p95/p99 15 / 355 / 2,409 ms. Redis command
  timeouts in the api from 2 s into the run.
- Run 2 (2 min warm-up added): stopped in its first judged step, 50/s. p50/p95/p99 9 / 35 / **108** ms against
  the 100 ms limit; 128 Redis slow-log entries.
- Lost: 0 in both (7,598 and 1,517 events; the extra stored event in each is a request k6 dropped when it aborted).
- Result: the laptop's noise floor is above S1's p99 limit even at 50/s, so S1 says nothing about Hookline's
  capacity here. **Max throughput comes from M9.**
- Fixed in the script: k6 judges thresholds on every sample since the start, not a recent window, so S1 now has
  per-step thresholds; S1 now has the warm-up docs/06 requires.

## 2026-12-29 — S6, outage recovery — 0 lost, every delivery succeeded after replay

- 20% of endpoints `/down` for the run; then healthy; then bulk replay of everything dead
- Events: 14,944 · deliveries 29,945 · ingest p50/p95/p99 76 / 561 / 1,153 ms · errors 0
- During the outage: 26,223 calls answered 503; 6,048 deliveries died (expected). Replay: 6,048 replayed, all
  succeeded; replay phase ~9.5 min for 2,000 endpoints (one API call each from a bash loop; not profiled).
- **Lost: 0** · Duplicates: 0 · Bad signatures: 0 · Dead at the end: **0**

**Earlier S6 runs (failed):**

- 2026-12-29 02:15 — **bad run**: the Mac went to sleep 2 min in and kept sleeping for ~3.5 h (k6 max request
  17 min 51 s). 7 bad signatures were webhooks signed before the sleep and received after, outside the timestamp
  tolerance. It also exposed two script bugs: the replay step found no endpoints (`psql -c` does not substitute
  `:'tenant_id'`), so 0 of 5,638 dead deliveries were replayed; and the receiver counters were not saved when the
  checks failed. Fixed; `run.sh` now keeps the Mac awake.
- 2026-12-29 10:31 — **did not run**: Docker Desktop restarted and stopped the stack before the first step.
- 2026-12-29 21:27 — 14,966 events, 0 lost, 0 duplicates, but **333 deliveries still dead after replay** (66
  endpoints, every replayed try `SKIPPED_CIRCUIT_OPEN`). Cause: the `fast-retries` profile shortened the retry
  ladder to ~38 s but kept the circuit's 60 s open time, doubling on each failed probe; circuits that had reopened
  twice stayed open 240 s, so the whole replay ladder ran inside one open period. **Fix:** the profile's circuit
  opens for 2 s doubling to 15 s, under the last retry gap (20 s), the same rule production follows (30 min < 5 h).

## 2026-12-29 — S5, scale-out 1 → 2 → 4 workers — 0 lost, 0 duplicates

- Events: 15,002 · deliveries 30,102 · 2nd worker joined at 1/3 of the run, 3rd and 4th at 2/3
- Ingest p50/p95/p99: 8 / 22 / 58 ms · errors 0 · dropped 0
- **Lost: 0** · Duplicates: 0 · Bad signatures: 0 · Dead: 0
- At 50/s one worker keeps up, so this checks that rebalancing loses and duplicates nothing; it does not measure
  peak lag or drain time (that needs a rate above one worker's capacity: M9).

## 2026-12-29 — S4, chaos (rerun) — 0 lost, 0.23% duplicates

- During the run: worker `kill -9` and restart, Redis frozen 20 s, Postgres restarted (broker kill skipped: one
  broker)
- Events: 14,997 · deliveries 29,850 · ingest p50/p95/p99 9 / 123 / 515 ms · errors 0
- **Lost: 0** · Duplicates: 70 (0.23%), from deliveries in flight when the worker was killed · Bad signatures: 0 ·
  Dead: 0
- Recovery time per fault not measured.

## 2026-12-28 — S4, chaos (first run) — 0 lost, R4 off by 3

- Events: 14,905 · deliveries 29,948 · ingest p99 934 ms · 17 requests rejected during the faults (the client is
  told to retry; not lost)
- **Lost: 0** · Duplicates: 247 (0.82%) · Bad signatures: 0 · **Dead: 5**; the receiver counted 3 more than
  Hookline's `succeeded`
- Cause, both in the test setup: (1) circuits that the S3 run before had opened on purpose were still open;
  (2) the local receiver keeps its ledger in the same Redis, so freezing Redis froze the receiver too. Probes sent
  as Redis froze hit the 15 s deadline; 3 of them had reached the receiver, which recorded them once Redis came
  back. The circuits reopened for 120 s and the ~38 s retry ladder ran out inside them.
- **Fix:** `run.sh` clears the load-test endpoints' circuit, in-flight and rate-limit state before each run;
  reconciliation reports receiver extras covered by dead deliveries as *late* (delivered after Hookline's deadline)
  instead of a mismatch.

## 2026-12-28 — S3, noisy neighbour — duplicates 17.5% → 0 after a fix

- 10% of endpoints: one third each `/slow?ms=2000`, `/down`, `/hang`
- Run 1: 2,996 events, **0 lost, 984 duplicates (17.5%)**, 385 dead (all on broken endpoints, expected)
- Cause: the HTTP pool allowed 25 connections per route (host:port), and all mock endpoints share one host.
  Calls to `/hang` held those 25 connections for 15 s each; calls to healthy endpoints waited for a connection,
  and the wait counted against their 15 s deadline. Some got a connection with almost no time left: the
  receiver answered 200, the deadline closed the connection first, and the retry delivered it again.
- **Fix:** per-route limit raised to the total (10,000); the Redis lease stays the per-endpoint cap (25).
  04-LLD §4.8 and ADR-009 updated.
- Run 2 (after the fix): 2,852 events, **0 lost, 0 duplicates**, 386 dead (expected) · ingest p99 3.3 s, dropped
  150 (laptop load average 50–90 at the time)
- Healthy-endpoint end-to-end p99 vs S2 (NFR-4) not measured.

## 2026-12-28 — S2, first smoke run — 0 lost

- 50 events/s, 3,000 planned · 2,961 accepted, 5,927 deliveries · ingest p50/p95/p99 20 / 119 / 223 ms
- **Lost: 0** · Duplicates: 0 · Dead: 0 · thresholds failed (p99 < 50 ms; 40 dropped: too few pre-started VUs,
  raised afterwards)
