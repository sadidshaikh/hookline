#!/usr/bin/env bash
# Seeds the load-test data set (docs/06 §3) into the local compose stack:
#   - removes the previous load-test tenant and all its rows (history included);
#   - creates tenant "hookline-loadtest"; its API key goes to loadtest/.run/api-key (mode 600, git-ignored), never
#     to the terminal;
#   - creates APPS applications and about 2 × APPS endpoints (seed.sql), all pointing at the mock receiver's /ok;
#   - gives every endpoint's secret to the receiver (its Redis db), piped, never printed.
#
#   loadtest/seed.sh                 # 5,000 apps, ~10,000 endpoints, receiver at http://localhost:8090
#   APPS=500 RECEIVER_BASE=http://receivers:8090 loadtest/seed.sh
set -euo pipefail

APPS="${APPS:-5000}"
RECEIVER_BASE="${RECEIVER_BASE:-http://localhost:8090}"
TENANT_NAME="hookline-loadtest"
HERE="$(cd "$(dirname "$0")" && pwd)"
ROOT="$(cd "$HERE/.." && pwd)"
COMPOSE=(docker compose --project-directory "$ROOT/deploy/compose")
RUN="$HERE/.run"
mkdir -p "$RUN"

psql() { "${COMPOSE[@]}" exec -T postgres psql -U hookline -d hookline -v ON_ERROR_STOP=1 -q "$@"; }

echo "Removing the previous load-test tenant, if any..."
psql -v name="$TENANT_NAME" > /dev/null <<'SQL'
with t as (select id from tenants where name = :'name')
, a as (delete from attempts   where tenant_id in (select id from t))
, d as (delete from deliveries where tenant_id in (select id from t))
, e as (delete from events     where tenant_id in (select id from t))
, n as (delete from endpoints  where tenant_id in (select id from t))
, s as (delete from endpoint_stats_hourly where tenant_id in (select id from t))
select 1;
delete from applications where tenant_id in (select id from tenants where name = :'name');
delete from tenants where name = :'name';
SQL

echo "Creating tenant $TENANT_NAME..."
umask 077
CREATED="$("$ROOT/scripts/create-tenant.sh" "$TENANT_NAME")"
sed -n 's/^API key: //p' <<<"$CREATED" > "$RUN/api-key"
TENANT_ID="$(sed -n 's/^Tenant: .*(\(.*\))$/\1/p' <<<"$CREATED")"
[[ -s "$RUN/api-key" && -n "$TENANT_ID" ]] || { echo "could not create the tenant" >&2; exit 1; }
echo "$TENANT_ID" > "$RUN/tenant-id"

echo "Seeding $APPS apps and their endpoints -> $RECEIVER_BASE ..."
psql -t -A -v tenant_id="$TENANT_ID" -v apps="$APPS" -v receiver_base="$RECEIVER_BASE" < "$HERE/seed.sql"

echo "Giving the receiver its secrets..."
# One "SET mr:secret:lt<k> <secret>" line per endpoint, straight from Postgres into redis-cli.
psql -t -A -v tenant_id="$TENANT_ID" <<'SQL' \
  | "${COMPOSE[@]}" exec -T redis redis-cli -n "${MOCK_RECEIVER_REDIS_DB:-1}" > /dev/null
select 'SET mr:secret:' || substring(url from '/(lt[0-9]+)$') || ' ' || secret
from endpoints where tenant_id = :'tenant_id';
SQL
COUNT="$("${COMPOSE[@]}" exec -T redis redis-cli -n "${MOCK_RECEIVER_REDIS_DB:-1}" --scan --pattern 'mr:secret:lt*' | wc -l | tr -d ' ')"
echo "Receiver now holds $COUNT load-test secrets."
echo "$APPS" > "$RUN/apps"
echo "Done. API key in $RUN/api-key; apps are app-00001 .. app-$(printf '%05d' "$APPS")."
