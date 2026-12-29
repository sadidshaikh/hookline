#!/usr/bin/env bash
# Checks R1-R5 (docs/06 §4) for a run and prints Lost and the duplicate rate.
#   loadtest/reconcile.sh <since, ISO-8601 UTC> <events k6 got 202/200 for>
# Exit code 0 when nothing is lost, nothing is still open and no signature failed.
set -euo pipefail
source "$(dirname "$0")/lib.sh"
SINCE="$1"; ACCEPTED="$2"

C="$(counts "$SINCE")"
STATS="$(receiver_stats)"
events=$(field events "$C"); expected=$(field expected_deliveries "$C"); deliveries=$(field deliveries "$C")
open=$(field open "$C"); succeeded=$(field succeeded "$C"); dead=$(field dead "$C")
unique=$(json_field unique <<<"$STATS"); duplicate=$(json_field duplicate <<<"$STATS")
bad=$(json_field bad_signature <<<"$STATS")

short() { (( $1 > $2 )) && echo $(( $1 - $2 )) || echo 0; }   # how many of $1 are missing from $2
row() { printf '  %-3s %-48s %12s %12s   %s\n' "$@"; }
mark() { [[ "$1" == "$2" ]] && echo ok || echo "MISMATCH"; }

echo "Reconciliation for the run since $SINCE"
row "" "check" "expected" "actual" ""
# More events than k6 counted is not loss: requests k6 gave up on (timeout, aborted run) that the API still stored.
r1="$(mark "$ACCEPTED" "$events")"; (( events > ACCEPTED )) && r1="ok, +$((events - ACCEPTED)) (see below)"
row R1 "events accepted by the API (k6) = events rows" "$ACCEPTED" "$events" "$r1"
row R2 "expected deliveries = deliveries rows" "$expected" "$deliveries" "$(mark "$expected" "$deliveries")"
row R3 "deliveries still pending or retrying" 0 "$open" "$(mark 0 "$open")"
# The receiver can hold more than Hookline counts as succeeded: a call Hookline gave up on (deadline hit) may still
# have reached it. Those are not lost, as long as dead deliveries cover the difference.
late=0; r4="$(mark "$succeeded" "$unique")"
if (( unique > succeeded && unique - succeeded <= dead )); then late=$(( unique - succeeded )); r4="ok, $late late (see below)"; fi
row R4 "succeeded deliveries = receiver unique" "$succeeded" "$unique" "$r4"
row R5 "receiver bad signatures" 0 "$bad" "$(mark 0 "$bad")"

lost=$(( $(short "$ACCEPTED" "$events") + $(short "$expected" "$deliveries") + $(short "$succeeded" "$unique") ))
rate=$(python3 -c "print(f'{($duplicate/$unique*100) if $unique else 0:.4f}')")
echo "  dead deliveries: $dead (expected only where endpoints were broken on purpose)"
(( late > 0 )) && echo "  note: $late dead deliveries reached the receiver after Hookline's deadline (delivered, but recorded as failed)"
(( events > ACCEPTED )) && echo "  note: $((events - ACCEPTED)) more events than k6 counted (requests k6 gave up on, by timeout or an aborted run, that the API still stored)"
echo "  LOST: $lost   duplicates: $duplicate ($rate% of unique)   bad signatures: $bad"
(( lost == 0 && open == 0 && bad == 0 ))
