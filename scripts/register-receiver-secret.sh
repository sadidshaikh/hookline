#!/usr/bin/env bash
# Stores an endpoint's signing secret for mock-receiver path /…/<n>, so the receiver can verify signatures.
# Reads the secret from stdin, so it never appears in the shell history or the process list:
#   … | scripts/register-receiver-secret.sh 1
# Local runs only: writes to the receiver's Redis database (MOCK_RECEIVER_REDIS_DB, default 1) in the compose Redis.
set -euo pipefail

n="${1:?usage: register-receiver-secret.sh <n>  (secret on stdin)}"
[[ "$n" =~ ^[A-Za-z0-9_-]+$ ]] || { echo "n must be letters, digits, _ or -" >&2; exit 1; }
# `|| [[ -n … ]]`: read fails at end of input without a newline (printf '%s'), which set -e would make silent.
IFS= read -r secret || [[ -n "$secret" ]]
[[ "$secret" == whsec_* ]] || { echo "stdin must be a whsec_ secret" >&2; exit 1; }

cd "$(dirname "$0")/../deploy/compose"
printf 'SET mr:secret:%s %s\n' "$n" "$secret" \
  | docker compose exec -T redis redis-cli -n "${MOCK_RECEIVER_REDIS_DB:-1}" > /dev/null
echo "secret registered for receiver $n"
