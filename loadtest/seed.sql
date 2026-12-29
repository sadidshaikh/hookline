-- Load-test data set (docs/06 §3): :apps applications, 1-3 endpoints each (average 2), all on the receiver's /ok
-- path. Endpoint k is receiver "lt<k>" (its secret goes to the receiver's Redis under mr:secret:lt<k>).
-- Run by seed.sh with psql variables tenant_id, apps, receiver_base.
\set ON_ERROR_STOP on

insert into applications (id, tenant_id, uid, name)
select uuidv7(), :'tenant_id', 'app-' || lpad(i::text, 5, '0'), 'Load-test app ' || i
from generate_series(1, :apps) as i;

-- App i gets 1 + (i mod 3) endpoints: 1, 2, 3, 1, 2, 3 ... so the average is 2.
-- Secret: 32 bytes from two random UUIDs (version 4, 244 random bits), base64 like WebhookSecret.encoded().
-- Good enough for synthetic test endpoints; real secrets come from SecureRandom in the api.
insert into endpoints (id, tenant_id, app_id, url, secret)
select uuidv7(), :'tenant_id', a.id,
       :'receiver_base' || '/ok/lt' || row_number() over (order by a.uid, e),
       'whsec_' || encode(decode(replace(gen_random_uuid()::text || gen_random_uuid()::text, '-', ''), 'hex'), 'base64')
from applications a
cross join lateral generate_series(1, 1 + (substr(a.uid, 5)::int % 3)) as e
where a.tenant_id = :'tenant_id';

select count(*) as apps from applications where tenant_id = :'tenant_id';
select count(*) as endpoints from endpoints where tenant_id = :'tenant_id';
