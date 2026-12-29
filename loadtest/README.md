# Load tests

Scenarios S1–S6 and the zero-loss reconciliation from [docs/06](../docs/06-testing-and-load-testing.md) §3–4.
Laptop runs check that the scripts and the system work; headline numbers come only from the benchmark
environment and are recorded in [BENCHMARKS.md](../BENCHMARKS.md).

Needs: the compose stack, the three services running, [k6](https://k6.io), `python3`.

## 1. Seed (once, or to start clean)

```bash
loadtest/seed.sh            # 5,000 apps, ~10,000 endpoints on the receiver's /ok, secrets given to the receiver
```

It replaces the previous load-test tenant (and all its history). The new tenant's API key is written to
`loadtest/.run/api-key` (mode 600, git-ignored) and never printed. `APPS=500` seeds fewer; `RECEIVER_BASE` sets
where endpoints point (default `http://localhost:8090`).

## 2. Run a scenario

```bash
RATE=200 EVENTS=100000 loadtest/run.sh s2
```

`run.sh` resets the receiver's counters and the load-test endpoints' circuit, in-flight and rate-limit state in
Redis, runs k6, waits for every delivery of the run to finish (succeeded or dead), saves the receiver's counters,
then runs `reconcile.sh`. It keeps the Mac awake while it runs (`caffeinate`); closing the lid still sleeps it. Output: `loadtest/.run/<scenario>-<time>/` (k6 summary, reconciliation,
receiver counters).

| | What `run.sh` does | Worker profile needed |
|---|---|---|
| `s1` | k6 ramps the rate (`START`, `STEP`, `MAX`, `STEP_SECONDS`) after a `WARMUP` s warm-up (default 120) until one step's own ingest p99 > 100 ms or > 0.1% errors; the step before it is the max | any |
| `s2` | k6 at `RATE` events/s until `EVENTS` events; first `WARMUP` s reported separately | any |
| `s3` | S2 with 10% of endpoints on `/slow?ms=2000`, `/down`, `/hang` (`endpoints.sh noisy`), restored after | `fast-retries` |
| `s4` | S2 while: worker `kill -9` and restart, Redis outage, Postgres restart, one broker killed (3-broker compose only) | any |
| `s5` | S2 starting with one worker; a 2nd worker joins at 1/3 of the run, 3rd and 4th at 2/3; extras stopped at the end | any |
| `s6` | S2 with 20% of endpoints `/down`; after they all die, endpoints recover, every dead delivery is bulk-replayed and must succeed | `fast-retries` |

Common settings: `BASE_URL` (api, default `http://localhost:8080`), `RECEIVER_URL` (default
`http://localhost:8090`), `DRAIN_TIMEOUT` (s, default 900). S4/S5 start workers themselves with
`./gradlew :worker:bootRun`: `WORKER_PORT` is the running worker's port (default 8081; S5 adds the next three
ports), `WORKER_PROFILES` its profiles. In S4 the restarted worker keeps running afterwards.

**Local differences from the benchmark:**
- Redis is frozen for 20 s instead of restarted: locally the receiver's ledger shares Hookline's Redis (database
  1), which keeps nothing on disk, so a restart would wipe the receiver's counters.
- Services started by hand need `HOOKLINE_REDIS_PORT` set the same way as when the compose stack was started:
  a `docker compose up` without it recreates Redis on the default port, empty, and the receiver loses its secrets
  (reload them with `seed.sh`, or the `SET mr:secret:…` step in it).
- The broker kill needs the 3-broker compose (`-f compose.yaml -f compose.cluster.yaml`); with one broker it is
  skipped.

## 3. Reconciliation

`reconcile.sh <since> <accepted>` checks R1–R5 for everything the load-test tenant created since `<since>` and exits
non-zero if anything is lost, still open, or badly signed:

| | Check |
|---|---|
| R1 | events k6 got 202/200 for = `events` rows |
| R2 | each event × its matching endpoints = `deliveries` rows |
| R3 | deliveries still `pending`/`retrying` = 0 |
| R4 | `succeeded` deliveries = receiver `unique` (extra receiver deliveries covered by dead ones are reported as late: they arrived after Hookline's deadline) |
| R5 | receiver `bad_signature` = 0 |

**Lost** = what is missing in R1 + R2 + R4. **Duplicates** = receiver `duplicate` (a webhook it had already
answered 2xx to, received again).

Run one scenario at a time: the receiver's counters cover everything it receives.

## Files

| File | |
|---|---|
| `seed.sh`, `seed.sql` | data set |
| `k6/common.js` | one "send event" request: random app, ~1 KB payload, half with an idempotency key |
| `k6/s1-max-throughput.js`, `k6/s2-steady.js` | the two load shapes; S3–S6 use S2 |
| `endpoints.sh ok\|noisy\|outage` | points endpoints at broken receiver modes and back |
| `run.sh`, `lib.sh`, `reconcile.sh`, `reconcile.sql` | driver, helpers, checks |
