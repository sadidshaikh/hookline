-- M11b (docs/08-dashboard.md §3.2-3.3, ADR-012).

-- An endpoint's deliveries, newest first, keyset-paged on (created_at, id). The status-filtered list uses the
-- existing deliveries_endpoint_status.
create index deliveries_endpoint_time on deliveries (endpoint_id, created_at desc, id desc);

-- Hourly counters per endpoint, written only by the history writer (like the other history tables: no foreign
-- keys, rows may arrive before the endpoint is known here). Incremented only from rows an insert or update
-- actually changed, so re-processing a Kafka batch adds nothing.
create table endpoint_stats_hourly (
  endpoint_id  uuid not null,
  hour         timestamptz not null,           -- start of the hour, UTC
  tenant_id    uuid not null,
  succeeded    bigint not null default 0,      -- attempts: SUCCEEDED
  failed       bigint not null default 0,      -- attempts: a call was made (or blocked) and did not succeed
  skipped      bigint not null default 0,      -- attempts: no call made (circuit open, endpoint disabled or deleted)
  dead         bigint not null default 0,      -- deliveries that became dead in this hour
  primary key (endpoint_id, hour)
);
create index endpoint_stats_tenant_hour on endpoint_stats_hourly (tenant_id, hour);
