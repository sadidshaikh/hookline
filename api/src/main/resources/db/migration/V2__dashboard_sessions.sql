-- Dashboard sessions (docs/08-dashboard.md §3.1, ADR-010). Written and read only by api.
-- The browser holds the session id; only its SHA-256 is stored, so a copy of this table opens no sessions.

create table dashboard_sessions (
  token_hash  text primary key,                 -- SHA-256 (hex) of the session id in the cookie
  tenant_id   uuid not null references tenants(id) on delete cascade,
  created_at  timestamptz not null default now(),
  expires_at  timestamptz not null              -- fixed at sign-in (8 h); no sliding renewal
);

create index dashboard_sessions_expiry on dashboard_sessions (expires_at);   -- the cleanup job's delete
