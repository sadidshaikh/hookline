# 04 — Data model

| | |
|---|---|
| Status | Accepted |
| Author | Sadid Shaikh |
| Date | 2026-12-20 |
| Related | [04 — Low-level design](04-low-level-design.md) · [03 — Architecture](03-architecture.md) |

Two kinds of data live in PostgreSQL:

- **Config:** tenants, applications, endpoints. Low volume, written synchronously by `api`, uses foreign keys.
- **History:** events, deliveries, attempts. High volume, written only by the history writer in batches (ADR-004). **No foreign keys**, because rows arrive from three topics in no guaranteed order. Every history table carries `tenant_id` and `app_id` so tenant queries never need a join.

Schema changes go through Flyway migrations (`V1__baseline.sql`, …).

## 1. Config tables

```sql
create table tenants (
  id            uuid primary key,
  name          text not null,
  api_key_hash  text not null unique,          -- SHA-256 of the API key; the raw key is never stored
  created_at    timestamptz not null default now()
);

create table applications (
  id          uuid primary key,
  tenant_id   uuid not null references tenants(id),
  uid         text not null,                    -- tenant-chosen, e.g. 'shoestore'
  name        text not null,
  created_at  timestamptz not null default now(),
  unique (tenant_id, uid)
);

create table endpoints (
  id                  uuid primary key,
  tenant_id           uuid not null references tenants(id),
  app_id              uuid not null references applications(id) on delete cascade,
  url                 text not null,
  secret              text not null,            -- 'whsec_' + base64(32 random bytes); never logged
  event_types         text[] not null default '{}',   -- empty = all event types
  rate_limit_per_sec  int  not null default 50 check (rate_limit_per_sec between 1 and 1000),
  status              text not null default 'active' check (status in ('active', 'disabled')),
  disabled_reason     text,                     -- 'manual' | 'gone'
  created_at          timestamptz not null default now(),
  updated_at          timestamptz not null default now()
);
create index endpoints_app_active on endpoints (app_id) where status = 'active';

-- M11a (V2): dashboard sessions (08 §3.1, ADR-010). Only the session id's SHA-256 is stored.
create table dashboard_sessions (
  token_hash  text primary key,
  tenant_id   uuid not null references tenants(id) on delete cascade,
  created_at  timestamptz not null default now(),
  expires_at  timestamptz not null              -- 8 h after sign-in; expired rows deleted every 10 min
);
create index dashboard_sessions_expiry on dashboard_sessions (expires_at);
```

## 2. History tables

```sql
create table events (
  id               uuid primary key,            -- UUIDv7, or derived from the idempotency key (see 04-LLD §2)
  tenant_id        uuid not null,
  app_id           uuid not null,
  event_type       text not null,
  payload          text not null,               -- raw JSON as received; text keeps the exact bytes and is cheaper to write than jsonb
  idempotency_key  text,
  created_at       timestamptz not null
);
create index events_app_time on events (app_id, created_at desc, id desc);

create table deliveries (
  id                uuid primary key,           -- name-based UUID of (event_id, endpoint_id)
  tenant_id         uuid not null,
  app_id            uuid not null,
  event_id          uuid not null,
  endpoint_id       uuid not null,
  status            text not null check (status in ('pending', 'retrying', 'succeeded', 'dead')),
  replay_no         int  not null default 0,    -- 0 = original; +1 per replay
  attempt_count     int  not null default 0,    -- highest attempt number seen in this replay cycle
  last_status_code  int,
  last_error        text,
  dead_reason       text,                       -- 'exhausted' | 'gone' | 'endpoint_disabled' | 'endpoint_deleted' | 'ssrf_blocked'
  next_attempt_at   timestamptz,
  created_at        timestamptz not null,       -- the event's created_at
  updated_at        timestamptz not null
);
create index deliveries_event on deliveries (event_id);
create index deliveries_endpoint_status on deliveries (endpoint_id, status, created_at desc);

create table attempts (
  id                uuid primary key,           -- UUIDv7 generated when the attempt runs
  tenant_id         uuid not null,
  delivery_id       uuid not null,
  endpoint_id       uuid not null,
  replay_no         int  not null,
  attempt_no        int  not null,
  outcome           text not null,              -- see 04-LLD §5.6
  status_code       int,                        -- null when no HTTP response
  latency_ms        int,
  error             text,
  response_snippet  text,                       -- first 256 bytes of the response body
  started_at        timestamptz not null
);
create index attempts_delivery on attempts (delivery_id, started_at);

-- M11b: an endpoint's delivery list, unfiltered
create index deliveries_endpoint_time on deliveries (endpoint_id, created_at desc, id desc);

-- M11b, ADR-012: hourly counters for the dashboard, kept by the history writer
create table endpoint_stats_hourly (
  endpoint_id  uuid not null,
  hour         timestamptz not null,           -- start of the hour, UTC (the attempt's started_at)
  tenant_id    uuid not null,
  succeeded    bigint not null default 0,      -- attempts SUCCEEDED
  failed       bigint not null default 0,      -- attempts that made a call (or were blocked) and did not succeed
  skipped      bigint not null default 0,      -- attempts that made no call
  dead         bigint not null default 0,      -- attempts that ended their delivery as dead
  primary key (endpoint_id, hour)
);
create index endpoint_stats_tenant_hour on endpoint_stats_hourly (tenant_id, hour);
```

### Why these keys and indexes

| Query (from the API) | Index used |
|---|---|
| List events of an app, newest first, with cursor | `events_app_time` |
| Deliveries of one event | `deliveries_event` |
| Dead deliveries of an endpoint since a time (bulk replay), endpoint delivery list filtered by status | `deliveries_endpoint_status` |
| Endpoint delivery list, all statuses, newest first, with cursor (M11b) | `deliveries_endpoint_time` |
| Hourly stats of an endpoint / of a tenant (M11b) | primary key of `endpoint_stats_hourly` / `endpoint_stats_tenant_hour` |
| Attempts of one delivery | `attempts_delivery` |
| Active endpoints of an app (fan-out cache load) | `endpoints_app_active` |

Every other index costs write throughput (02, C1), so there are no others.

Event paging (M7b): the event list pages on `(created_at, id)`, not on the id alone like the other lists, because an event sent with an idempotency key has an id derived from the key, which is not time-ordered. The cursor still holds only the last event's id; the query looks up that event's `created_at` by primary key and continues with `(created_at, id) < (…)`, which Postgres evaluates inside the `events_app_time` index scan (checked with `EXPLAIN`).

### How the history writer keeps rows correct

Rows arrive at least once and out of order. Each write is an **idempotent upsert**:

- **events and attempts:** `insert … on conflict (id) do nothing`. A duplicate message writes nothing.
- **endpoint_stats_hourly (counters):** a counter can't be made idempotent by an upsert of its own, since adding twice is
  wrong. So the attempts are inserted in a CTE with `returning id`, and the same statement adds to the counters only
  the attempts that insert returned: a re-processed batch returns none. One statement:
  `with batch as (select * from unnest(…arrays…)), inserted as (insert into attempts … on conflict do nothing
  returning id) insert into endpoint_stats_hourly … from batch join inserted … on conflict (endpoint_id, hour) do
  update set succeeded = s.succeeded + excluded.succeeded, …`. Two writers racing on the same batch (rebalance):
  the second insert waits on the primary key, then conflicts, so it returns nothing and counts nothing.
- **deliveries:** one ordering rule for every update. Each change carries a *precedence key* `(replay_no, succeeded ? 1 : 0, attempt_count)`; a row is only overwritten by a change with a higher key.

```sql
insert into deliveries (id, tenant_id, app_id, event_id, endpoint_id, status, replay_no,
                        attempt_count, last_status_code, last_error, dead_reason,
                        next_attempt_at, created_at, updated_at)
values (…)
on conflict (id) do update set
  status = excluded.status, replay_no = excluded.replay_no, attempt_count = excluded.attempt_count,
  last_status_code = excluded.last_status_code, last_error = excluded.last_error,
  dead_reason = excluded.dead_reason, next_attempt_at = excluded.next_attempt_at,
  updated_at = excluded.updated_at
where (deliveries.replay_no, (deliveries.status = 'succeeded')::int, deliveries.attempt_count)
    < (excluded.replay_no,  (excluded.status  = 'succeeded')::int, excluded.attempt_count);
```

What the rule guarantees:

- A late "pending" row (from `deliveries`) never overwrites a result that already arrived from `attempts`.
- Within one replay cycle, `succeeded` is never overwritten by a later failure (a duplicate run after a crash can't undo a success).
- A replay (higher `replay_no`) always resets the row to `pending`.

Event paging and the endpoint delivery list (M11b) use the same `(created_at, id)` keyset: delivery ids are derived from event and endpoint, so not time-ordered either.

Postgres refuses to update the same row twice in one multi-row statement, so the writer first collapses each batch to one change per delivery ID, using the same precedence key.

## 3. Redis keys

Keys for one endpoint share the hash tag `{endpointId}`, so a Lua script can touch all of them in one call, and the keys stay together if Redis is later sharded (02, section 9).

| Key | Type | Purpose | TTL |
|---|---|---|---|
| `idem:{tenantId}:{appId}:{key}` | string `PENDING:<eventId>:<bodyHash>` or `DONE:<eventId>:<bodyHash>` | Ingest idempotency (04-LLD §2) | 60 s while pending, 24 h when done |
| `ep:{endpointId}:cb` | hash: `state`, `failures`, `open_until`, `open_count`, `probe_until` | Circuit breaker | 1 day after last change |
| `ep:{endpointId}:rl` | hash: `tokens`, `ts` | Token bucket | 1 h after last use |
| `ep:{endpointId}:inflight` | sorted set: member = attempt ID, score = lease expiry | In-flight leases (bulkhead) | 1 h after last use |

The in-flight count is a sorted set of **leases** rather than a counter, so a worker that crashes mid-call can't leak a slot forever. Expired leases are removed on the next check.

## 4. Retention

v1 truncates history tables between load-test runs. At sustained scale (02, section 5), the three history tables would become range-partitioned by `created_at` with whole days dropped; the `(id)` primary keys would become `(id, created_at)`.
