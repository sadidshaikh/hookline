-- ★ Gate: runs once before every webhook POST (docs/04-low-level-design.md §4.5).
--
-- Three checks for one endpoint, in one atomic step, so many workers calling at once can't race each other:
--   1. circuit breaker   is the endpoint known to be down?
--   2. in-flight lease   are too many calls to it already running?   (bulkhead: one slow endpoint holds ≤ cap calls)
--   3. token bucket      are we over its calls-per-second limit?
--
-- Nothing is written unless all three pass. A refused call leaves no lease, takes no token and doesn't become the
-- half-open probe. (The design text checks the lease before the token and undoes it on WAIT; deciding first and
-- writing last is the same result with nothing to undo.)
--
-- Same answer for the same attempt. The worker retries this script when Redis doesn't answer in time, with the
-- same attemptId. The first run may still have gone through on the Redis side and taken the lease. Without step 0 the
-- retry would count that lease against the cap, could answer DEFER, and the lease would stay taken for lease ms with
-- no call behind it. Under load (many timeouts) those leases fill the cap and everything gets deferred.
--
-- Time comes from Redis TIME, not from the caller, so clock differences between workers don't matter.
--
-- KEYS[1] ep:{id}:cb        hash  state (closed|open|half_open), failures, open_count, open_until, probe, probe_until
-- KEYS[2] ep:{id}:inflight  zset  member = attemptId, score = lease expiry (ms)
-- KEYS[3] ep:{id}:rl        hash  tokens, ts (ms of the last refill)
-- The {id} hash tag keeps all three keys on one Redis Cluster slot, which a multi-key script needs.
--
-- ARGV[1] attemptId   ARGV[2] in-flight cap   ARGV[3] lease ms
-- ARGV[4] rate (tokens per second)   ARGV[5] burst (bucket size)   ARGV[6] probe timeout ms
--
-- Returns {code, n}:
--   {'OK', 0}      go ahead
--   {'OK', 1}      go ahead; this call is the half-open probe
--   {'OPEN', ms}   circuit open; ms until a probe is allowed
--   {'DEFER', 0}   in-flight cap reached
--   {'WAIT', ms}   no token; one will be ready in ms

local t = redis.call('TIME')
local now = tonumber(t[1]) * 1000 + math.floor(tonumber(t[2]) / 1000)

local attempt  = ARGV[1]
local cap      = tonumber(ARGV[2])
local lease_ms = tonumber(ARGV[3])
local rate     = tonumber(ARGV[4])
local burst    = tonumber(ARGV[5])
local probe_ms = tonumber(ARGV[6])

-- Expired leases belong to calls whose worker died; drop them first.
redis.call('ZREMRANGEBYSCORE', KEYS[2], '-inf', now)

-- 0. This attempt already passed (an earlier run whose reply was lost): repeat that answer, take nothing new.
if redis.call('ZSCORE', KEYS[2], attempt) then
  if redis.call('HGET', KEYS[1], 'probe') == attempt then
    return {'OK', 1}
  end
  return {'OK', 0}
end

-- 1. Circuit. Decide only; the probe is claimed at the end.
local cb = redis.call('HMGET', KEYS[1], 'state', 'open_until', 'probe_until')
local state = cb[1] or 'closed'
local become_probe = false
if state == 'open' then
  local open_until = tonumber(cb[2])
  if now < open_until then
    return {'OPEN', open_until - now}
  end
  become_probe = true                    -- open time is over: this caller tests the endpoint
elseif state == 'half_open' then
  local probe_until = tonumber(cb[3])
  if now < probe_until then
    return {'OPEN', probe_until - now}   -- a probe is out; everyone else waits for its result
  end
  become_probe = true                    -- the probe never reported (its worker died): take over
end

-- 2. In-flight lease.
if redis.call('ZCARD', KEYS[2]) >= cap then
  return {'DEFER', 0}
end

-- 3. Token bucket: refill for the time since the last call, up to burst.
local rl = redis.call('HMGET', KEYS[3], 'tokens', 'ts')
local tokens = tonumber(rl[1]) or burst
local ts = tonumber(rl[2]) or now
tokens = math.min(burst, tokens + math.max(0, now - ts) * rate / 1000)
if tokens < 1 then
  return {'WAIT', math.ceil((1 - tokens) * 1000 / rate)}
end

-- All passed: take the token, the lease and (maybe) the probe.
redis.call('HSET', KEYS[3], 'tokens', tokens - 1, 'ts', now)
redis.call('PEXPIRE', KEYS[3], math.ceil(burst / rate * 1000) + 1000)   -- a full bucket needs no key

redis.call('ZADD', KEYS[2], now + lease_ms, attempt)
redis.call('PEXPIRE', KEYS[2], lease_ms * 2)

if become_probe then
  redis.call('HSET', KEYS[1], 'state', 'half_open', 'probe', attempt, 'probe_until', now + probe_ms)
  return {'OK', 1}
end
return {'OK', 0}
