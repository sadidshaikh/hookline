#!/usr/bin/env bash
# Points some seeded endpoints at broken receiver modes, or all back to /ok. Changes the rows directly; the
# worker's endpoint cache picks the change up within 30 s (hookline.cache.endpoint-refresh).
#
#   loadtest/endpoints.sh noisy    # S3: every 10th endpoint -> /slow?ms=2000, /down or /hang in turn (10%)
#   loadtest/endpoints.sh outage   # S6: every 5th endpoint -> /down (20%)
#   loadtest/endpoints.sh ok       # everything back to /ok
set -euo pipefail
source "$(dirname "$0")/lib.sh"
MODES='(ok|slow|down|hang|flaky|limit|gone)'

case "${1:-}" in
  ok)     SET="regexp_replace(url, '/$MODES/(lt[0-9]+).*\$', '/ok/\\2')"; WHERE="true" ;;
  noisy)  SET="regexp_replace(url, '/$MODES/(lt[0-9]+).*\$',
                 case (substring(url from 'lt([0-9]+)')::int / 10) % 3
                   when 0 then '/slow/\\2?ms=2000' when 1 then '/down/\\2' else '/hang/\\2' end)"
          WHERE="substring(url from 'lt([0-9]+)')::int % 10 = 0" ;;
  outage) SET="regexp_replace(url, '/$MODES/(lt[0-9]+).*\$', '/down/\\2')"
          WHERE="substring(url from 'lt([0-9]+)')::int % 5 = 0" ;;
  *) echo "usage: endpoints.sh ok|noisy|outage" >&2; exit 2 ;;
esac

psql -v tenant_id="$TENANT_ID" <<SQL
update endpoints set url = $SET, updated_at = now() where tenant_id = :'tenant_id' and $WHERE;
select substring(url from '/$MODES/') as mode, count(*) from endpoints where tenant_id = :'tenant_id' group by 1 order by 1;
SQL
