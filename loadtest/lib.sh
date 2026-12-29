# Shared helpers for the load-test scripts. Sourced, not run.
HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
ROOT="$(cd "$HERE/.." && pwd)"
RUN="$HERE/.run"
COMPOSE=(docker compose --project-directory "$ROOT/deploy/compose")
BASE_URL="${BASE_URL:-http://localhost:8080}"
RECEIVER_URL="${RECEIVER_URL:-http://localhost:8090}"

[[ -s "$RUN/api-key" && -s "$RUN/tenant-id" ]] || { echo "Run loadtest/seed.sh first." >&2; exit 1; }
TENANT_ID="$(cat "$RUN/tenant-id")"

psql() { "${COMPOSE[@]}" exec -T postgres psql -U hookline -d hookline -v ON_ERROR_STOP=1 -q -t -A "$@"; }

# Prints "events=.. expected_deliveries=.. deliveries=.. open=.. succeeded=.. dead=.." for the run since $1.
counts() { psql -v tenant_id="$TENANT_ID" -v since="$1" < "$HERE/reconcile.sql"; }

# field <name> <"a=1 b=2" line>
field() { tr ' ' '\n' <<<"$2" | sed -n "s/^$1=//p"; }

receiver_stats() { curl -sf "$RECEIVER_URL/stats"; }
receiver_reset() { curl -sf -X DELETE "$RECEIVER_URL/stats" > /dev/null; }
json_field() { python3 -c "import json,sys; print(json.load(sys.stdin).get('$1', 0))"; }

# Sends the API key on stdin to curl's config, so it isn't in the process list.
api() {
  local method="$1" path="$2"
  printf 'header = "Authorization: Bearer %s"\n' "$(cat "$RUN/api-key")" \
    | curl -s -K - -X "$method" "$BASE_URL$path"
}

# Clears circuit, in-flight and rate-limit state (Redis db 0) of the load-test tenant's endpoints, so a scenario
# does not start with circuits an earlier one opened on purpose. Run only while no delivery is in flight.
reset_endpoint_state() {
  psql -v tenant_id="$TENANT_ID" <<<"select 'DEL ep:{' || id || '}:cb ep:{' || id || '}:inflight ep:{' || id || '}:rl' from endpoints where tenant_id = :'tenant_id'" \
    | "${COMPOSE[@]}" exec -T redis redis-cli -n 0 > /dev/null
}

log() { printf '%s  %s\n' "$(date +%H:%M:%S)" "$*"; }
