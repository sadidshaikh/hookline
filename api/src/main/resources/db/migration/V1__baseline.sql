-- Hookline baseline schema. Source of truth: docs/04-data-model.md.
-- Config tables (tenants, applications, endpoints) are written by api and use foreign keys.
-- History tables (events, deliveries, attempts) are written only by the worker's history writer,
-- in batches and possibly out of order, so they have no foreign keys (ADR-004).

-- ---------- Config ----------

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

-- ---------- History ----------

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
