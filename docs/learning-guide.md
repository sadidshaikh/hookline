# Learning guide

What to read, in what order, to understand every decision in these docs. Each design step lists its concepts. "Now" means read before or during that step; "Later" means read while building.

## Part 1 — How capacity estimation is done

Capacity estimation (also called back-of-the-envelope math) answers one question: **which part of the system runs out first, and what does that force us to design differently?** It is rough on purpose: round everything, use powers of ten, and be off by 2× without worrying.

### The method, step by step

1. **Start from the requirements.** Take the target load (events/s), the size of each item (1 KB) and the multipliers (fan-out 2, retries 5%). These are the *inputs*. See [02, section 2](02-capacity.md#2-inputs-benchmark-target).
2. **Follow one event through the system** and count what it causes at each component: 1 event → 1 Kafka message → 2 deliveries → ~2.1 HTTP calls → ~7 Postgres row writes → ~4 Redis calls. These are the *multiplication factors*.
3. **For each component, compute four resources:**
   | Resource | Formula | Example from 02 |
   |---|---|---|
   | Throughput | rate × size | 10,000 deliveries/s × 1.3 KB = 13 MB/s into Kafka |
   | Storage | rate × size × retention (or × run length) | 1M events × 2.5 KB = 2.5 GB in Postgres |
   | Concurrency | rate × time per request (Little's Law) | 1,000/s × 15 s = 15,000 calls in flight |
   | Operations | rate × operations per item | 5,000 × 7 = 35,000 row writes/s |
4. **Compare each number with what the component can roughly do** (table below). If a number is above or close to the limit, you found a bottleneck.
5. **Write the consequence as a design decision.** Example: 35,000 row writes/s is far beyond one-commit-per-row, so writes must be batched. That consequence, not the number, is the point.
6. **Ask "what breaks at 10× and 100×?"** This is the scaling story interviewers ask for.

### Shortcuts worth memorising

| Fact | Value |
|---|---|
| Seconds in a day | 86,400 ≈ 10⁵ |
| 1 million per day | ≈ 12 per second |
| 1,000 per second | ≈ 86 million per day |
| Round trip inside one data centre | ~0.5 ms |
| Read from RAM | ~100 ns |
| Random read from SSD | ~0.1 ms |
| Redis, one instance | ~100,000+ simple ops/s |
| Postgres, one commit per row | thousands of commits/s (disk-bound, one flush per commit) |
| Postgres, batched inserts | tens to hundreds of thousands of rows/s |
| Kafka, one broker | tens to hundreds of MB/s |

These are orders of magnitude, not promises. The benchmark replaces them with measured numbers.

### Resources

| Resource | Why | Time |
|---|---|---|
| Alex Xu, *System Design Interview* Vol 1, ch. 2 "Back-of-the-envelope estimation" | The standard short introduction | 20 min |
| Alex Xu, *System Design Interview* Vol 1, ch. 3 "A framework for system design interviews" | The order we follow in these docs: requirements → estimate → high-level → deep dive | 20 min |
| `donnemartin/system-design-primer` on GitHub: "Powers of two table" and "Latency numbers every programmer should know" | Free; the numbers above and where they come from | 15 min |
| Wikipedia, "Little's law" | The one formula for concurrency | 10 min |
| Jun Rao (Confluent blog), "How to choose the number of topics/partitions in a Kafka cluster?" | Where the partition reasoning in 02 comes from | 15 min |
| PostgreSQL docs, "Populating a Database" (Performance Tips chapter) | Why batching and `COPY` beat row-by-row inserts | 10 min |
| Redis docs, "Redis benchmark" | Where the Redis ops/s figure comes from | 10 min |

## Part 2 — System design concepts, by design step

### Step 01 — Requirements

| Concept | One line | Resource |
|---|---|---|
| Functional vs non-functional requirements | What it does vs how fast, reliable and big it must be | Alex Xu Vol 1, ch. 3 |
| SLIs, SLOs, percentiles (p50/p99) | Measured indicators, targets for them, and why averages hide the slow tail | Google SRE book (free at sre.google), ch. 4 "Service Level Objectives"; Kleppmann, *Designing Data-Intensive Applications* (DDIA), ch. 1 |
| Delivery guarantees | At-most-once, at-least-once, exactly-once, and why HTTP makes exactly-once impossible | DDIA, the stream processing chapter; Confluent blog, "Exactly-once Semantics Are Possible: Here's How Kafka Does It" |

### Step 03 — High-level design (next)

| Concept | One line | Resource |
|---|---|---|
| Message queues vs logs | A queue hands out and deletes jobs; a log (Kafka) keeps an ordered history that consumers read at their own position | Confluent Developer "Kafka 101" course (free); *Kafka: The Definitive Guide* 2nd ed. (free from Confluent), ch. 1–4 |
| Partitions, keys, consumer groups | How Kafka spreads work and keeps per-key order | Same, ch. 3–4 |
| Durability: `acks=all`, replication, `min.insync.replicas` | When a write is really safe | *Kafka: The Definitive Guide*, ch. 7 "Reliable Data Delivery" |
| Async processing and decoupling | Reply fast, do slow work later from a durable buffer | DDIA, the stream processing chapter |
| Database as a queue (`SKIP LOCKED`) | The main alternative to Kafka for our decision record | PostgreSQL docs, `SELECT … FOR UPDATE SKIP LOCKED` |
| Dual writes and the transactional outbox | Why writing to a database *and* Kafka is risky, and the standard fix | microservices.io, "Transactional outbox" (Chris Richardson) |
| Decision records (ADRs) | One short page per important choice | Michael Nygard, "Documenting Architecture Decisions" |
| Diagrams | Context and container views | c4model.com |

### Step 04 — Low-level design

| Concept | One line | Resource |
|---|---|---|
| Idempotency | Doing something twice has the same effect as once | Stripe blog, "Designing robust and predictable APIs with idempotency" (Brandur Leach) |
| Offset commits and processing semantics | Commit before or after the side effect decides loss vs duplicates | *Kafka: The Definitive Guide*, ch. 4 (commits and offsets) |
| Delayed retries on Kafka | Retry topics per delay, dead-letter queue | Uber Engineering, "Building Reliable Reprocessing and Dead Letter Queues with Apache Kafka" |
| Exponential backoff and jitter | Spread retries out so they don't arrive in waves | AWS Architecture Blog, "Exponential Backoff And Jitter" (Marc Brooker); AWS Builders' Library, "Timeouts, retries, and backoff with jitter" |
| Circuit breaker | Stop calling something that keeps failing; probe later | Martin Fowler, "CircuitBreaker" |
| Rate limiting, token bucket | Allow a steady rate with short bursts | Alex Xu Vol 1, ch. 4 "Design a rate limiter"; Stripe blog, "Scaling your API with rate limiters" |
| Bulkheads, timeouts, stability patterns | Keep one failure from spreading | Michael Nygard, *Release It!* (2nd ed.), "Stability Patterns" chapter |
| Head-of-line blocking, per-key parallelism | One slow message holding back the rest of its partition | Confluent blog, "Introducing Confluent Parallel Consumer" |
| Virtual threads | Cheap blocking threads for I/O-heavy work | JEP 444 (openjdk.org) |
| State machines | Model every status and every allowed transition explicitly | Any intro; we draw ours in Mermaid |
| Atomic operations in Redis | Lua scripts run as one step, so no race between read and write | Redis docs, "Scripting with Lua" |

### Step 05 — Failure modes and security

| Concept | One line | Resource |
|---|---|---|
| Failure-mode analysis | For each component: what if it's slow, down, or returns garbage? | AWS Builders' Library, "Avoiding insurmountable queue backlogs" |
| Isolation | Keep a bad tenant or endpoint from hurting others | AWS Builders' Library, "Workload isolation using shuffle-sharding" |
| HMAC signatures, replay protection | Prove who sent a message, reject old copies | Standard Webhooks spec (standardwebhooks.com) |
| SSRF and DNS rebinding | Don't let user-supplied URLs reach your internal network | OWASP "Server Side Request Forgery Prevention Cheat Sheet" |

### Step 06 — Testing and load testing

| Concept | One line | Resource |
|---|---|---|
| Load-test design, open vs closed models | Fixed arrival rate vs fixed number of users, and why it changes the results | k6 docs, "Open and closed models" |
| Coordinated omission | How load tools hide slow requests | Gil Tene, talk "How NOT to Measure Latency" |
| Testing with real dependencies | Kafka, Postgres and Redis in tests | Testcontainers docs |

## Part 3 — If you read only three things

1. **Alex Xu, *System Design Interview* Vol 1, ch. 2–4.** The method, estimation and rate limiting.
2. **Kleppmann, *Designing Data-Intensive Applications*, ch. 1 and the stream processing chapter.** Reliability, percentiles and delivery guarantees.
3. **Uber's "Reliable Reprocessing and Dead Letter Queues with Apache Kafka".** This is exactly Hookline's retry design.
