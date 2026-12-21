# 02 — Capacity estimation

| | |
|---|---|
| Status | Accepted (estimates; replaced by measured numbers in `BENCHMARKS.md`) |
| Author | Sadid Shaikh |
| Date | 2026-12-20 |
| Previous | [01 — Requirements](01-requirements.md) |

Back-of-the-envelope math: rough numbers, rounded generously, to find out **which part of the system breaks first** before designing it. The goal is not precision; it is the design consequences in [section 8](#8-design-consequences).

## 1. Environments

The design is sized for the **benchmark** environment. The laptop is only where the code is developed and tested, and it simply runs at whatever rate it can manage.

| | Dev (laptop) | Benchmark (rented cloud machines) |
|---|---|---|
| Purpose | Development, integration tests, functional runs of every load-test scenario at low rate | Headline numbers: max throughput, the 1M-event run, chaos, isolation |
| Hardware | Apple M2, 8 cores, 16 GB; Docker Compose | Separate machines so the load generator and fake receivers never steal CPU from Hookline (section 7) |
| Kafka | 1 broker (dev profile); 3 for local durability checks | 3 brokers |
| Cost | Free | A few hours of rented machines; prices checked when booking (step 06) |

## 2. Inputs (benchmark target)

| Symbol | Meaning | Value | Source |
|---|---|---|---|
| E | Events ingested per second (peak target) | **5,000 /s** (S1 finds the real ceiling) | NFR-5 |
| F | Average endpoints per event (fan-out) | 2 | Assumption |
| D | Deliveries per second = E × F | 10,000 /s | Derived |
| A | Attempts per second ≈ D × 1.05 (5% need a retry) | ~10,500 /s | Assumption |
| S | Average payload | 1 KB | Assumption |
| N | Endpoints in the load test | ~10,000 | Assumption |
| — | Headline run | 1,000,000 events = 2,000,000 deliveries; ≈ 200 s at 5,000/s | NFR-5 |

## 3. Kafka

**Throughput**

| Topic | Messages/s | Size each | MB/s |
|---|---|---|---|
| `events` | 5,000 | ~1.2 KB (payload + metadata) | 6 |
| `deliveries` (assuming it carries the payload, see Q4) | 10,000 | ~1.3 KB | 13 |
| retry tiers | ~500 | ~1.3 KB | 0.7 |
| **Total produced** | | | **~20 MB/s** |
| × replication factor 3 | | | ~60 MB/s written across 3 brokers (~20 MB/s each) |

A single broker handles tens to hundreds of MB/s on an SSD. **Kafka is not the bottleneck.**

**Disk for one 1M-event run**

```
events      1M × 1.2 KB = 1.2 GB
deliveries  2M × 1.3 KB = 2.6 GB
                         ------
                          3.8 GB  × 3 replicas ≈ 11.4 GB uncompressed
```

JSON compresses well with `lz4` (roughly 2–3×), so about 4–6 GB in practice. Use short retention and delete topics between runs.

**Partitions**

Partitions are chosen for **parallelism and isolation**, not throughput:

- One partition is consumed by at most one consumer in a group, so the partition count caps the number of useful worker instances.
- `deliveries` is keyed by `endpointId`, so endpoints share partitions. With N endpoints and P partitions, each partition carries about N / P endpoints, all of which can be held up by one slow endpoint (head-of-line blocking). More partitions means fewer neighbours.

| Topic | Partitions | Why |
|---|---|---|
| `events` | 12 | Fan-out is cheap; 12 allows up to 12 instances |
| `deliveries` | 48 | 10,000 / 48 ≈ 208 endpoints per partition; room to scale workers |
| 5 retry tiers | 12 each | Low volume |
| `dlq` | 3 | Very low volume |

Total: 123 partitions × 3 replicas = 369 partition replicas. Kafka handles thousands per broker, so this is fine.

## 4. Concurrency: Little's Law

> **L = λ × W.** Requests in flight = arrival rate × time each one takes.

This tells us how many HTTP calls the workers must hold open at the same time.

| Situation | λ (deliveries/s) | W (time per call) | L (in flight) |
|---|---|---|---|
| All receivers healthy | 10,000 | ~20 ms | **200** |
| 10% of endpoints slow (2 s) | 1,000 | 2 s | **2,000** |
| 10% of endpoints hang until the 15 s timeout (before circuits open) | 1,000 | 15 s | **15,000** |

Thousands of blocked calls at once is the normal failure case, not an edge case.

- With platform threads, each blocked call holds an OS thread with ~1 MB of reserved stack. 15,000 of them is expensive and slow to schedule.
- With **virtual threads**, each blocked call costs a few KB.

Little's Law also shows that a **rate limit is not a concurrency limit.** An endpoint limited to 50 deliveries/s that takes 15 s per call has 50 × 15 = 750 calls in flight. A per-endpoint cap on in-flight calls (a bulkhead) is needed as well; it is designed in step 04.

## 5. PostgreSQL

**Writes per event**

| Write | Rows per event |
|---|---|
| Insert event | 1 |
| Insert deliveries | 2 |
| Insert attempts | ~2.1 |
| Update delivery status | ~2 |
| **Total** | **~7 row writes** |

5,000 events/s × 7 ≈ **35,000 row writes/s.**

- **One transaction per row** means one WAL flush (fsync) per row. A single Postgres instance manages a few thousand to low tens of thousands of commits/s depending on the disk. **Not enough.**
- **Batches of ~500 rows** mean 35,000 / 500 = 70 commits/s. **Easy.**

So every hot-path write must be batched, and done asynchronously, off the ingest path. Postgres is the component most likely to need tuning in the benchmark (batch size, connection pool, indexes).

**Storage**

| Row | Approx. size incl. indexes |
|---|---|
| event (1 KB JSON payload) | ~1.15 KB |
| delivery | ~0.22 KB |
| attempt (response snippet capped at 256 B) | ~0.35 KB |

Per event: 1.15 + 2 × 0.22 + 2.1 × 0.35 ≈ 2.3 KB. Add dead row versions left by updates until vacuum runs, and it comes to **~2.5–3 KB per event.**

| Scenario | Storage |
|---|---|
| One 1M-event run | **~3 GB.** Fine. |
| 5,000 events/s for 24 h, every day | 432 M events/day × 2.5 KB ≈ **1.1 TB/day**, ≈ 7.5 TB for 7-day retention |

The second row is why the target rate is a peak rate and not a 24/7 rate (see 01, section 8). At that scale you would need time-partitioned tables dropped daily, payloads in object storage, and history in a column store. Out of scope for v1, but a strong interview answer.

## 6. Redis

**Operations**

| Use | ops/s |
|---|---|
| Before each attempt: check circuit + take rate-limit token (one Lua script) | ~10,500 |
| After each attempt: record success/failure for the circuit | ~10,500 |
| Ingest idempotency `SET NX` (if every event has a key) | 5,000 |
| **Total** | **~26,000** |

A single Redis instance handles 100,000+ simple ops/s, so this is about a quarter of one instance. Each call adds a network round trip of under 1 ms, which is acceptable.

**Memory**

| Key | Size |
|---|---|
| Idempotency keys, 1M-event run (~150 B each) | ~150 MB |
| Circuit + rate-limit state, 10,000 endpoints | ~4 MB |
| Idempotency keys at 5,000/s for a full 24 h TTL | 432 M × 150 B ≈ **65 GB** |

The last row shows a 24 h idempotency window is cheap for tests but expensive at sustained scale. A real system would shorten the window or keep keys in the database.

**Network** is not a concern: ~6.5 MB/s of ingest in and ~16 MB/s of outbound webhooks.

## 7. Benchmark topology

Put load generation and fake receivers on their own machines, so the measured numbers reflect Hookline and not the test harness competing for CPU.

| Machine | Runs | Rough size |
|---|---|---|
| `infra` | 3 Kafka brokers, PostgreSQL, Redis | 16 vCPU, 32 GB, NVMe SSD |
| `app` | `api` + `worker` instances | 8–16 vCPU, 16 GB |
| `load` | k6, Prometheus, Grafana | 4–8 vCPU |
| `receivers` | `mock-receiver` | 4–8 vCPU |

Everything still runs with Docker Compose (one compose file per machine), so nothing about the design changes between dev and benchmark. Exact machine types and costs are chosen in step 06.

## 8. Design consequences

| # | Finding | Consequence for the design |
|---|---|---|
| C1 | 35,000 row writes/s; one commit per row is too slow | All hot-path Postgres writes are **batched and asynchronous**; ingest never writes to Postgres |
| C2 | Up to 15,000 HTTP calls in flight when receivers hang (Little's Law) | **Virtual threads** for delivery, plus a **per-endpoint in-flight cap** in addition to the rate limit |
| C3 | Kafka uses well under its capacity | Partition counts are set by parallelism and head-of-line isolation, not throughput |
| C4 | Load generator and receivers would distort the numbers if co-located | Separate benchmark machines (section 7) |
| C5 | A 1M run writes ~4–11 GB to Kafka | `lz4` compression, short retention, clean between runs |
| C6 | 24 h idempotency keys cost ~65 GB at sustained peak | Fine for v1; at scale, shorten the TTL or move keys to the database |
| C7 | History grows ~1.1 TB/day at sustained peak | v1 truncates between runs; at scale, time-partitioned tables + object storage |

## 9. What changes at 10× and 100×

| Scale | What breaks first | Fix |
|---|---|---|
| 10× (50,000 events/s) | Postgres: ~350,000 row writes/s on one instance | `COPY`-based bulk writes, time-partitioned tables, a separate history database; more brokers and workers |
| 10× | Redis: ~260,000 ops/s, beyond one instance | Redis Cluster sharded by `endpointId` |
| 100× (500,000 events/s) | Postgres as the history store | Move attempts/history to a column store (e.g. ClickHouse); payloads to object storage; Kafka sized by throughput; multiple regions |
