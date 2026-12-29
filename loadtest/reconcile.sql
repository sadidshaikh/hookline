-- Reconciliation counts for one run (docs/06 §4): everything of the load-test tenant created at or after :since.
-- Run by run.sh / reconcile.sh with psql variables tenant_id and since. One line: name=value pairs.
\set ON_ERROR_STOP on
with ev as (
  select id, app_id, event_type from events where tenant_id = :'tenant_id' and created_at >= :'since'
), de as (
  select status from deliveries where tenant_id = :'tenant_id' and created_at >= :'since'
)
select 'events='              || (select count(*) from ev)
    -- R2: each event × the endpoints its fan-out should have matched (active, filter empty or containing its type).
    || ' expected_deliveries=' || (select count(*) from ev join endpoints en on en.app_id = ev.app_id
                                    where en.status = 'active'
                                      and (cardinality(en.event_types) = 0 or ev.event_type = any(en.event_types)))
    || ' deliveries='          || (select count(*) from de)
    || ' open='                || (select count(*) from de where status in ('pending', 'retrying'))
    || ' succeeded='           || (select count(*) from de where status = 'succeeded')
    || ' dead='                || (select count(*) from de where status = 'dead');
