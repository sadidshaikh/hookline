# Resume bullets — candidates

Every candidate, to pick from and edit later. Rules they follow:

- **Numbers only from measured runs** ([BENCHMARKS.md](../BENCHMARKS.md)). Laptop runs say so; they are correctness
  results, not throughput claims.
- **No throughput or latency headline yet.** Those wait for the cloud benchmark (M9); placeholders are at the end.
- Each bullet notes where the claim can be checked, so it holds up in an interview.

Pick 3–5 for the resume; keep the rest for interviews.

## One-line project descriptions

1. Hookline — multi-tenant webhook delivery platform (Java 25, Spring Boot, Kafka, PostgreSQL, Redis) with signed
   delivery, hours of retries, per-endpoint isolation and replay; load-tested to zero lost events.
2. Hookline — a Svix/Stripe-style webhook delivery service built from a written design (requirements, capacity
   estimates, 9 ADRs) through implementation, observability and load testing.
3. Hookline — event delivery platform on Kafka that keeps a slow or broken customer endpoint from slowing anyone
   else down, with a reconciliation that proves no accepted event is lost.

## System design and architecture

4. Designed and built a multi-tenant webhook platform end to end: requirements, capacity estimates, high- and
   low-level design and 9 architecture decision records, then 4 services implemented milestone by milestone
   against that design. *(docs/, DECISIONS.md)*
5. Made Kafka the system of record for in-flight work: ingest replies `202` only after an `acks=all` write, and
   PostgreSQL history is written by a separate batched writer, keeping the database off the hot path.
   *(ADR-001, 003, 004)*
6. Implemented retries as five Kafka retry-tier topics (about 6 tries over about 8 hours, exponential backoff
   with jitter) instead of a database scheduler, so pending retries survive crashes with no polling.
   *(04-LLD §4.1)*
7. Separated fan-out (Kafka transactions, exactly-once between topics) from delivery (at-least-once, idempotent
   by `webhook-id`), and documented the duplicate case instead of hiding it. *(ADR-007, NFR-9)*
8. Chose blocking code on Java 25 virtual threads over a reactive stack for the HTTP delivery path, keeping the
   code simple while running thousands of concurrent webhook calls. *(ADR-006)*

## Concurrency and Kafka internals

9. Wrote a custom Kafka consumer loop with per-partition out-of-order offset tracking: deliveries run in parallel
   on virtual threads, offsets commit only up to the lowest unfinished record, and a bounded per-partition window
   pauses partitions that get too far ahead. *(ADR-008, OffsetTracker, DeliveryConsumerLoop, PartitionPauser)*
10. Scaled delivery horizontally with consumer-group rebalancing: adding workers 1 → 4 mid-run lost and duplicated
    nothing (15,002 events, 30,102 deliveries, laptop). *(BENCHMARKS.md, S5)*

## Distributed state with Redis and Lua

11. Built per-endpoint rate limiting (token bucket), an in-flight cap and a circuit breaker shared across all
    worker instances, each decided in one atomic Redis Lua script. *(gate.lua, result.lua; 04-LLD §4.5)*
12. Found and fixed a lease leak in the Redis gate script: a retry after a client timeout could take a second
    in-flight lease; the script now recognises a re-run of the same attempt and repeats its answer, with
    regression tests for the cap, the token and the circuit probe. *(04-LLD §4.5 "Fix found in M7")*
13. Made the circuit breaker fail closed on Redis outages and the idempotency check fail open, each a documented
    trade-off between availability and duplicates. *(05-failure-modes)*

## Reliability, measured (laptop runs)

14. Proved zero data loss with a reconciliation that matches every accepted event to stored events, expected
    deliveries and webhooks the receiver verified: a 99,578-event run (199,199 deliveries) reconciled with 0 lost
    and 0 duplicates. *(BENCHMARKS.md, S2)*
15. Ran chaos tests during live load (worker `kill -9`, Redis frozen 20 s, PostgreSQL restarted): 0 events lost,
    0.23% duplicate deliveries, all from in-flight work at the moment of the kill. *(BENCHMARKS.md, S4)*
16. Verified outage recovery: with 20% of endpoints down, 6,048 deliveries exhausted their retries; after recovery,
    bulk replay delivered all 6,048 with 0 lost and 0 duplicates. *(BENCHMARKS.md, S6)*
17. Load-tested a noisy-neighbour mix (10% of endpoints slow, down or hanging): 0 lost and, after the fix in #18,
    0 duplicates. Healthy endpoints' latency against the baseline is not measured yet (see #32).
    *(BENCHMARKS.md, S3)*

## Debugging and performance (problems the load tests found)

18. Traced 17.5% duplicate deliveries under load to an HTTP connection pool shared per host: hanging endpoints
    starved healthy ones on the same host until their deadline fired after the receiver had answered `200`.
    Fixed by moving the per-endpoint limit fully to Redis; duplicates went to 0. *(BENCHMARKS.md, S3; ADR-009)*
19. Found that a shortened retry profile let the circuit breaker stay open longer than the whole retry ladder,
    so replayed deliveries died unsent; fixed by tying circuit timing to the ladder (the longest open time stays
    under the last retry gap) and documented the rule. *(BENCHMARKS.md, S6; 04-LLD §4.1)*
20. Diagnosed load-test noise down to its source (Redis commands of 12 ms in a CPU-starved Docker VM), and
    recorded failed and invalid runs alongside successful ones instead of only the good numbers.
    *(BENCHMARKS.md)*

## Security

21. Implemented Standard Webhooks signing (HMAC-SHA256, timestamped, constant-time verification) and SHA-256-hashed
    API keys; secrets and payloads never appear in logs. *(FR-7, NFR-8)*
22. Blocked SSRF with a custom DNS resolver on Apache HttpClient that rejects private, loopback, link-local and
    cloud-metadata addresses and is used for the connection itself, closing DNS-rebinding. *(ADR-009, FR-16)*
23. Capped receiver influence on the worker: a hard 15 s deadline per call even against byte-at-a-time responses,
    no redirects, and only the first 1 KB of a response read. *(04-LLD §4.8)*

## API and product features

24. Built a REST API for tenants: applications, endpoints with event-type filters and rate limits, event ingest
    with 24-hour idempotency keys, keyset-paginated delivery history down to each attempt, and single or bulk
    replay. *(api/openapi.yaml, FR-1 to FR-13)*
25. Handled receiver signals correctly: `429` honours `Retry-After`; `410 Gone` disables the endpoint; dead
    deliveries go to a dead-letter topic with their reason. *(FR-10, FR-11)*

## Observability

26. Instrumented the platform with Micrometer and Prometheus: end-to-end delivery latency, gate decisions,
    circuit transitions, consumer lag as message age, retry lateness; 10 alert rules and a 22-panel Grafana
    dashboard provisioned as code; structured JSON logs with event and delivery ids. *(NFR-10, deploy/compose)*

## Testing

27. Wrote 189 automated tests, including Testcontainers integration tests against real Kafka, PostgreSQL and
    Redis for every delivery-outcome classification and both Lua scripts. *(./gradlew build)*
28. Built a k6 load-test suite (steady load, ramp, noisy neighbour, chaos, scale-out, outage and replay) with
    open-model arrival rates and automatic zero-loss reconciliation after every run. *(loadtest/)*

## After the cloud benchmark (M9): fill in, don't use yet

29. Sustained **[X] events/s ([Y] deliveries/s)** with ingest p99 **[Z] ms** and end-to-end p99 **[W] s** on a
    4-machine cloud setup; a 1,000,000-event run reconciled with 0 lost. *(needs S1, S2 in the cloud)*
30. Survived the loss of 1 of 3 Kafka brokers during a load test with 0 lost events and **[N]%** duplicates;
    recovered in **[T] s**. *(needs S4 with 3 brokers)*
31. Delivery throughput scaled **[A]× from 1 to 4 workers**. *(needs S5 at a rate above one worker's capacity)*
32. Healthy endpoints' p99 stayed within **[P]%** of baseline with 10% of endpoints broken. *(needs S3 vs S2 e2e)*
33. Found and fixed **[bottleneck]**, raising throughput from **[before]** to **[after]**. *(needs the
    optimisation loop)*
