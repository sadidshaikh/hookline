#!/usr/bin/env bash
# Creates Hookline's topics. Partition counts: docs/02-capacity.md §3 and docs/04-low-level-design.md §4.1.
# Idempotent: existing topics are left alone.
set -euo pipefail

BOOTSTRAP="${BOOTSTRAP:-localhost:9094}"
RF="${REPLICATION_FACTOR:-1}"
MIN_ISR="${MIN_ISR:-1}"
KT="${KAFKA_TOPICS:-/opt/kafka/bin/kafka-topics.sh}"

DAY_MS=86400000
WEEK_MS=604800000

# name | partitions | retention.ms
# Retry and deferred topics hold records until they are due (up to 5 h for tier 5), so 24 h is plenty.
TOPICS=(
  "hookline.events|12|$DAY_MS"
  "hookline.deliveries|48|$DAY_MS"
  "hookline.retry.1|12|$DAY_MS"
  "hookline.retry.2|12|$DAY_MS"
  "hookline.retry.3|12|$DAY_MS"
  "hookline.retry.4|12|$DAY_MS"
  "hookline.retry.5|12|$DAY_MS"
  "hookline.deferred|12|$DAY_MS"
  "hookline.attempts|12|$DAY_MS"
  "hookline.dlq|3|$WEEK_MS"
  "hookline.poison|1|$WEEK_MS"
)

for entry in "${TOPICS[@]}"; do
  IFS='|' read -r name partitions retention <<< "$entry"
  "$KT" --bootstrap-server "$BOOTSTRAP" --create --if-not-exists \
    --topic "$name" \
    --partitions "$partitions" \
    --replication-factor "$RF" \
    --config min.insync.replicas="$MIN_ISR" \
    --config retention.ms="$retention"
done

echo "Topics on $BOOTSTRAP:"
"$KT" --bootstrap-server "$BOOTSTRAP" --list
