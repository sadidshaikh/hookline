#!/usr/bin/env bash
# Creates a tenant in the local Postgres and prints its API key ONCE. Only the key's SHA-256 hash is stored.
#
#   scripts/create-tenant.sh PayFast
#
# Requires the compose stack to be running (deploy/compose). The key is not saved anywhere: copy it now.
set -euo pipefail

NAME="${1:?usage: create-tenant.sh <tenant name>}"
COMPOSE_DIR="$(cd "$(dirname "$0")/../deploy/compose" && pwd)"

# 32 random bytes, base64url without padding, with a recognisable prefix (helps secret scanners spot leaks).
KEY="hk_$(openssl rand -base64 32 | tr '+/' '-_' | tr -d '=\n')"
if command -v sha256sum > /dev/null; then
  HASH="$(printf '%s' "$KEY" | sha256sum | cut -d' ' -f1)"
else
  HASH="$(printf '%s' "$KEY" | shasum -a 256 | cut -d' ' -f1)"
fi

# psql variables (:'name') are quoted by psql itself, so the name can't break out of the SQL string.
TENANT_ID="$(printf "insert into tenants (id, name, api_key_hash) values (uuidv7(), :'name', :'hash') returning id;\n" |
  docker compose --project-directory "$COMPOSE_DIR" exec -T postgres \
    psql -U hookline -d hookline -v ON_ERROR_STOP=1 -q -t -A -v name="$NAME" -v hash="$HASH" -f -)"

echo "Tenant:  $NAME ($TENANT_ID)"
echo "API key: $KEY"
echo "Store the key now; it is not shown again."
