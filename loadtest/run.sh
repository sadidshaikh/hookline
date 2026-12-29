#!/usr/bin/env bash
# Runs one load-test scenario from docs/06 §3 against services that are already running, waits for the backlog to
# drain, and reconciles (R1-R5). Results go to loadtest/.run/<scenario>-<time>/.
#
#   loadtest/run.sh s1|s2|s3|s4|s5|s6
#
# Environment (defaults in brackets):
#   BASE_URL [http://localhost:8080]   RECEIVER_URL [http://localhost:8090]
#   RATE [100] events/s   EVENTS [10000]   WARMUP [120] s     (S2-S6)
#   START/STEP/MAX/STEP_SECONDS                              (S1, see k6/s1-max-throughput.js)
#   DRAIN_TIMEOUT [900] s to wait for open deliveries to finish
#   S4/S5 start and stop workers themselves: WORKER_PORT [8081] is the running one, WORKER_PROFILES [local] its
#   profiles. S3 and S6 need the worker in fast-retries mode, or broken endpoints keep deliveries open for hours.
set -euo pipefail
source "$(dirname "$0")/lib.sh"
SCENARIO="${1:?usage: run.sh s1|s2|s3|s4|s5|s6}"
RATE="${RATE:-100}"; EVENTS="${EVENTS:-10000}"; WARMUP="${WARMUP:-120}"; DRAIN_TIMEOUT="${DRAIN_TIMEOUT:-900}"
WORKER_PORT="${WORKER_PORT:-8081}"; WORKER_PROFILES="${WORKER_PROFILES:-local}"
OUT="$RUN/$SCENARIO-$(date +%Y%m%d-%H%M%S)"; mkdir -p "$OUT"

k6_s2() { k6 run -q -e BASE_URL="$BASE_URL" -e RATE="$RATE" -e EVENTS="$EVENTS" -e WARMUP="$WARMUP" \
            --summary-export "$OUT/k6-summary.json" "$HERE/k6/s2-steady.js" | tee "$OUT/k6.txt"; }

# Starts one more worker on port $1 (S4 restart, S5 scale-out). Waits until it is healthy.
start_worker() {
  local port="$1"
  log "starting a worker on port $port"
  (cd "$ROOT" && nohup ./gradlew -q :worker:bootRun \
      --args="--spring.profiles.active=$WORKER_PROFILES --server.port=$port" > "$OUT/worker-$port.log" 2>&1 &)
  for _ in $(seq 1 120); do curl -sf "localhost:$port/actuator/health" > /dev/null && { log "worker $port up"; return; }; sleep 1; done
  log "worker $port did not come up; see $OUT/worker-$port.log"
}
worker_pid() { lsof -t -iTCP:"$1" -sTCP:LISTEN 2>/dev/null | head -1; }
# Extra workers S5 started (listed in a file: they are started from a background subshell) stop when the run ends.
# The worker S4 restarts is not listed: it replaces the one that was running and keeps running.
cleanup() {
  [[ -f "$OUT/extra-workers" ]] || return 0
  while read -r port; do pid=$(worker_pid "$port"); [[ -n "$pid" ]] && kill "$pid" && log "stopped worker $port"; done < "$OUT/extra-workers"
  true
}
trap cleanup EXIT

wait_for_drain() {
  local since="$1" accepted="$2" deadline=$(( $(date +%s) + DRAIN_TIMEOUT )) c
  while :; do
    c="$(counts "$since")"
    log "drain: $c"
    if (( $(field open "$c") == 0 && $(field events "$c") >= accepted
          && $(field deliveries "$c") >= $(field expected_deliveries "$c") )); then return 0; fi
    (( $(date +%s) > deadline )) && { log "drain timed out after ${DRAIN_TIMEOUT}s"; return 0; }
    sleep 10
  done
}

# --- chaos (S4): one fault at a time while S2 runs ------------------------------------------------------------
chaos() {
  sleep "$((WARMUP + 30))"
  local pid; pid=$(worker_pid "$WORKER_PORT")
  log "chaos: kill -9 the worker on $WORKER_PORT (pid $pid)"; kill -9 "$pid"
  sleep 10; start_worker "$WORKER_PORT"
  sleep 30
  # Locally the receiver's ledger shares Hookline's Redis (db 1) and Redis keeps nothing on disk, so a restart
  # would wipe the receiver's counters too. Locally Redis is frozen for 20 s instead; the benchmark restarts it.
  log "chaos: Redis frozen for 20 s"; "${COMPOSE[@]}" pause redis > /dev/null; sleep 20; "${COMPOSE[@]}" unpause redis > /dev/null
  sleep 30
  log "chaos: restart Postgres"; "${COMPOSE[@]}" restart postgres > /dev/null
  sleep 30
  if "${COMPOSE[@]}" ps --services 2>/dev/null | grep -qx kafka-2; then
    log "chaos: kill broker kafka-2 for 60 s"; "${COMPOSE[@]}" kill kafka-2 > /dev/null; sleep 60; "${COMPOSE[@]}" start kafka-2 > /dev/null
  else
    log "chaos: one broker only (no compose.cluster.yaml): broker kill skipped"
  fi
  log "chaos: done"
}

# --- scale-out (S5): 1 worker, then 2, then 4 --------------------------------------------------------------------
scale_out() {
  sleep "$(( (EVENTS / RATE) / 3 ))"
  start_worker $((WORKER_PORT + 1)); echo $((WORKER_PORT + 1)) >> "$OUT/extra-workers"
  sleep "$(( (EVENTS / RATE) / 3 ))"
  for port in $((WORKER_PORT + 2)) $((WORKER_PORT + 3)); do start_worker "$port"; echo "$port" >> "$OUT/extra-workers"; done
}

receiver_reset
reset_endpoint_state
# A Mac that sleeps mid-run stalls requests for minutes and makes the run meaningless. Keep it awake until this
# script exits (closing the lid still sleeps it).
command -v caffeinate > /dev/null && { caffeinate -i -s -w $$ & }

SINCE="$(date -u +%Y-%m-%dT%H:%M:%SZ)"; sleep 1
log "$SCENARIO starting; run window from $SINCE; results in $OUT"

case "$SCENARIO" in
  s1) k6 run -q -e BASE_URL="$BASE_URL" ${START:+-e START=$START} ${STEP:+-e STEP=$STEP} ${MAX:+-e MAX=$MAX} \
        ${STEP_SECONDS:+-e STEP_SECONDS=$STEP_SECONDS} --summary-export "$OUT/k6-summary.json" \
        "$HERE/k6/s1-max-throughput.js" | tee "$OUT/k6.txt" || true ;;
  s2) k6_s2 || true ;;
  s3) "$HERE/endpoints.sh" noisy; log "waiting 35 s for worker caches"; sleep 35; k6_s2 || true ;;
  s4) chaos & CHAOS=$!; k6_s2 || true; wait "$CHAOS" ;;
  s5) log "S5 expects exactly one worker running now (port $WORKER_PORT)"; scale_out & SCALE=$!; k6_s2 || true; wait "$SCALE" ;;
  s6) "$HERE/endpoints.sh" outage; log "waiting 35 s for worker caches"; sleep 35; k6_s2 || true ;;
  *) echo "unknown scenario $SCENARIO" >&2; exit 2 ;;
esac

ACCEPTED="$(python3 -c "import json; print(int(json.load(open('$OUT/k6-summary.json'))['metrics'].get('events_accepted', {}).get('count', 0)))")"
log "k6 done: $ACCEPTED events accepted"

if [[ "$SCENARIO" == s6 ]]; then
  # S6: the outage ends, everything that died is replayed, and every delivery must end succeeded.
  wait_for_drain "$SINCE" "$ACCEPTED"
  "$HERE/endpoints.sh" ok; log "outage over; waiting 35 s for worker caches"; sleep 35
  replayed=0
  # psql substitutes :'tenant_id' only in SQL read from stdin, not in -c.
  for ep in $(psql -v tenant_id="$TENANT_ID" <<<"select id from endpoints where tenant_id = :'tenant_id'
                and substring(url from 'lt([0-9]+)')::int % 5 = 0"); do
    cursor=""
    while :; do
      r="$(api POST "/v1/endpoints/$ep/replay?since=$SINCE${cursor:+&cursor=$cursor}")"
      replayed=$(( replayed + $(json_field replayed <<<"$r") ))
      cursor="$(python3 -c "import json,sys; print(json.load(sys.stdin).get('nextCursor') or '')" <<<"$r")"
      [[ -z "$cursor" ]] && break
    done
  done
  log "replayed $replayed dead deliveries"
fi

wait_for_drain "$SINCE" "$ACCEPTED"
[[ "$SCENARIO" == s3 ]] && "$HERE/endpoints.sh" ok > /dev/null
receiver_stats > "$OUT/receiver-stats.json"   # before reconcile: a failed reconcile ends the script
"$HERE/reconcile.sh" "$SINCE" "$ACCEPTED" | tee "$OUT/reconcile.txt"
