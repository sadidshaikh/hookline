# 01 — Requirements

| | |
|---|---|
| Status | Accepted |
| Author | Sadid Shaikh |
| Date | 2026-12-20 |
| Next | [02 — Capacity estimation](02-capacity.md) |

## 1. Problem

Companies that send webhooks (payment gateways, e-commerce platforms, SaaS tools) all rebuild the same hard parts: retries, signing, isolating broken receivers, and proving nothing was lost. **Hookline** does this as a service. A tenant sends each event to Hookline once, and Hookline delivers it reliably to every subscribed endpoint.

Running example: **PayFast** (a payment gateway, the tenant) uses Hookline to notify **ShoeStore** (one of PayFast's merchants) when a payment succeeds.

## 2. Glossary

| Term | Meaning | Example |
|---|---|---|
| Tenant | A company that sends webhooks through Hookline. Authenticates with an API key. | PayFast |
| Application | One of the tenant's own customers who receives webhooks. Identified by a tenant-chosen `uid`. | `shoestore` |
| Endpoint | A URL owned by an application, plus a signing secret, an event-type filter, a rate limit and a status. | `https://shoestore.in/payfast-webhook` |
| Event | One message sent by the tenant: type, JSON payload, optional idempotency key. | `payment.succeeded` for `pay_123` |
| Delivery | One event bound for one endpoint. An event matching 3 endpoints creates 3 deliveries. | `pay_123` → ShoeStore's URL |
| Attempt | One HTTP call for a delivery, with its status code, latency and error. | Attempt 2: HTTP 503 after 120 ms |
| Dead delivery | A delivery that failed every retry. Kept in the dead-letter queue (DLQ) and replayable. | ShoeStore down for 12 hours |
| Receiver | The server behind an endpoint. Not controlled by Hookline. | ShoeStore's backend |

## 3. Users

| User | Interacts through | Needs |
|---|---|---|
| Tenant developer | REST API with an API key | Register apps and endpoints, send events, inspect and replay deliveries |
| Receiver (the tenant's customer) | Incoming signed HTTP POSTs | Verify each webhook is genuine, drop duplicates |
| Operator (me) | Grafana, logs | See throughput, latency, failures, backlog; prove zero loss |

## 4. Functional requirements

Priority: **M** = must have for v1, **S** = should have, **C** = could have (only if time allows).

| ID | Requirement | Priority |
|---|---|---|
| FR-1 | Tenants authenticate with `Authorization: Bearer <api key>`. Keys are stored only as SHA-256 hashes. | M |
| FR-2 | A tenant can create, get and list its applications. | M |
| FR-3 | A tenant can create, list, update (URL, event-type filter, rate limit), disable, re-enable and delete endpoints. The signing secret is shown once, at creation. | M |
| FR-4 | A tenant can send an event (`eventType`, JSON `payload` up to 64 KB, optional `idempotencyKey`). Hookline replies `202` with an `eventId` once the event is stored durably. | M |
| FR-5 | Sending the same `idempotencyKey` again within 24 h returns the original `eventId` and publishes nothing new. | M |
| FR-6 | Each event fans out to one delivery per active endpoint of the application whose filter matches the event type (an empty filter matches everything). | M |
| FR-7 | Each delivery is an HTTPS POST signed per the Standard Webhooks spec (`webhook-id`, `webhook-timestamp`, `webhook-signature` using HMAC-SHA256). `webhook-id` is the same on every retry. | M |
| FR-8 | Any 2xx response within the timeout is success. Anything else (non-2xx, timeout, connection error) is a failure and is retried. | M |
| FR-9 | Failed deliveries retry about 6 times over about 8 hours, with exponential backoff and jitter. A config profile ("fast mode") shrinks the schedule to seconds for tests. | M |
| FR-10 | `429` responses honour `Retry-After`. `410 Gone` kills the delivery immediately and disables the endpoint. | M |
| FR-11 | After the last attempt, a delivery is marked dead and published to the DLQ. | M |
| FR-12 | A tenant can replay one delivery, or all dead deliveries of an endpoint since a given time. | M |
| FR-13 | A tenant can list events of an application, the deliveries of an event, and the attempts of a delivery (status code, latency, error, first bytes of the response). | M |
| FR-14 | Each endpoint has a rate limit (default 50 deliveries/s) shared across all worker instances. | M |
| FR-15 | Each endpoint has a circuit breaker shared across all worker instances: after repeated failures Hookline stops calling it for a while, then probes. | M |
| FR-16 | SSRF protection: only HTTPS (HTTP allowed in local mode), no redirects, and URLs resolving to private, loopback, link-local or otherwise internal addresses (IPv4 and IPv6) are rejected at registration and again at delivery time. | M |
| FR-17 | Signing-secret rotation with an overlap window where both secrets sign. | C |
| FR-18 | Auto-disable an endpoint that has failed continuously for a long period. | C |

## 5. Non-functional requirements

These are the SLOs (service level objectives). Every design choice in later docs must trace back to one of them.

| ID | Requirement | Target | How it is measured |
|---|---|---|---|
| NFR-1 | **Durability.** No event is lost once `202` is returned, including through the loss of 1 of 3 Kafka brokers, worker crashes and Redis restarts. | 0 lost | Reconciliation after every load and chaos test: 202s sent vs deliveries stored vs unique `webhook-id`s received |
| NFR-2 | Ingest latency | p99 < 50 ms at the target rate | `hookline.ingest.requests` timer, k6 |
| NFR-3 | End-to-end delivery latency to a healthy endpoint (event accepted → 2xx received), first attempt | p99 < 2 s | `hookline.delivery.e2e.latency` timer |
| NFR-4 | **Isolation.** With 10% of endpoints slow or down, healthy endpoints' end-to-end p99 stays close to the all-healthy baseline. | within 20% of baseline | Load test S3 compared with S2 |
| NFR-5 | Throughput on the benchmark environment (rented cloud machines, see 02) | sustain 5,000 events/s (about 10,000 deliveries/s); headline run of 1,000,000 events. The laptop is for development and runs at whatever rate it can. | k6 + Grafana; numbers and hardware recorded in `BENCHMARKS.md` |
| NFR-6 | Horizontal scaling. `api` is stateless; adding `worker` instances raises delivery throughput up to the Kafka partition count. | Linear-ish from 1 to 4 workers | Benchmark with 1, 2, 4 workers |
| NFR-7 | Availability. No single `api` or `worker` instance is a single point of failure. Postgres and Redis run as single instances (an accepted risk for v1; behaviour when they fail is designed in step 05). | — | Chaos test |
| NFR-8 | Security. API keys hashed; secrets and payloads never logged; signatures compared in constant time; SSRF rules per FR-16. | — | Unit tests, code review |
| NFR-9 | Duplicates. At-least-once means duplicates are possible; their rate is measured, not hidden. | reported per run | Receiver-side counts |
| NFR-10 | Observability. Metrics for ingest rate and latency, delivery outcomes, end-to-end latency, consumer lag, open circuits and DLQ size; structured JSON logs carrying `eventId`, `deliveryId`, `endpointId`. | — | One Grafana dashboard |
| NFR-11 | Retention. Delivery history kept for 7 days. | 7 days | — |
| NFR-12 | Reproducibility. The whole stack starts with one command and the 1M-event run can be reproduced from the README. | — | — |

## 6. Delivery guarantees (the contract with tenants and receivers)

- **At-least-once.** Every accepted event is delivered to every matching endpoint at least once, or ends up dead in the DLQ after the retry window.
- **Not exactly-once.** A receiver can process a webhook while its `200` reply is lost (network drop, timeout, worker crash before recording success). Hookline cannot tell this apart from "never received", so it must retry. Receivers dedupe on `webhook-id`.
- **No ordering guarantee.** Retries let a later event overtake an earlier one. Receivers must not depend on order.

## 7. Out of scope for v1

Exactly-once delivery · ordering guarantees · destinations other than HTTP(S) · payload transformations · per-tenant ingest quotas and fair scheduling · web UI · multi-region · Kubernetes and autoscaling · encryption of secrets at rest · billing.

## 8. Assumptions

- Average payload around 1 KB; maximum 64 KB.
- Average fan-out of 2 endpoints per event.
- 5,000 applications and about 10,000 endpoints in load tests.
- In a normal run, about 95% of first attempts succeed.
- The target rate is a peak/test rate, not sustained 24/7 (see [02 — Capacity](02-capacity.md) for why that matters).

## 9. Open questions

| # | Question | Resolved in |
|---|---|---|
| Q1 | What happens when Redis is down: should the rate limiter and circuit breaker fail open or closed? What about ingest idempotency? | 05 — Failure modes |
| Q2 | Does a delivery skipped because its circuit is open use up one of its retry attempts? | 04 — Low-level design |
| Q3 | What happens to a delivery that is rate-limited (no token)? | 04 — Low-level design |
| Q4 | Does a delivery message on Kafka carry the payload, or only a reference to it? | 04 — Low-level design |
