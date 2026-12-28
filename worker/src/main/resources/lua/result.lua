-- ★ Result: runs once after every webhook POST that the gate let through (docs/04-low-level-design.md §4.5).
--
-- Frees the call's in-flight lease and feeds the outcome to the endpoint's circuit breaker:
--
--   closed     SUCCESS  → failures = 0
--              FAILURE  → failures + 1; at the threshold → open
--              NEUTRAL  → nothing (4xx, 429, 410: the receiver is up and answering)
--   half_open  only the probe's own result counts:
--              SUCCESS  → closed, open_count = 0 (the next opening starts from the base time again)
--              FAILURE  → open again, for twice as long
--              NEUTRAL  → closed, open_count kept (it answered, so it's up; if it fails again it opens for longer)
--   open       nothing: these are calls that started before the circuit opened
--
-- Opening: open for base × 2^open_count, at most max; open_count + 1.
--
-- KEYS[1] ep:{id}:cb   KEYS[2] ep:{id}:inflight   (see gate.lua)
-- ARGV[1] attemptId   ARGV[2] SUCCESS|FAILURE|NEUTRAL   ARGV[3] failure threshold
-- ARGV[4] open base ms   ARGV[5] open max ms
-- Returns {state after, change}: change is 'opened', 'closed' or 'none'. The worker counts the changes (M7 metrics).

local t = redis.call('TIME')
local now = tonumber(t[1]) * 1000 + math.floor(tonumber(t[2]) / 1000)

local attempt   = ARGV[1]
local signal    = ARGV[2]
local threshold = tonumber(ARGV[3])
local base_ms   = tonumber(ARGV[4])
local max_ms    = tonumber(ARGV[5])
local KEEP_MS   = 24 * 3600 * 1000      -- an endpoint quiet for a day loses its circuit history

redis.call('ZREM', KEYS[2], attempt)

local cb = redis.call('HMGET', KEYS[1], 'state', 'failures', 'open_count', 'probe')
local state = cb[1] or 'closed'
local open_count = tonumber(cb[3]) or 0

local function open()
  local period = math.min(max_ms, base_ms * 2 ^ open_count)
  redis.call('HSET', KEYS[1], 'state', 'open', 'open_until', now + period, 'open_count', open_count + 1,
             'failures', 0)
  redis.call('HDEL', KEYS[1], 'probe', 'probe_until')
  redis.call('PEXPIRE', KEYS[1], KEEP_MS)
  return {'open', 'opened'}
end

if state == 'closed' then
  if signal == 'SUCCESS' then
    if (tonumber(cb[2]) or 0) > 0 then
      redis.call('HSET', KEYS[1], 'failures', 0)
    end
  elseif signal == 'FAILURE' then
    local failures = redis.call('HINCRBY', KEYS[1], 'failures', 1)
    redis.call('PEXPIRE', KEYS[1], KEEP_MS)
    if failures >= threshold then
      return open()
    end
  end
  return {'closed', 'none'}
end

if state == 'half_open' and cb[4] == attempt then
  if signal == 'SUCCESS' then
    redis.call('DEL', KEYS[1])
    return {'closed', 'closed'}
  elseif signal == 'FAILURE' then
    return open()
  end
  redis.call('HSET', KEYS[1], 'state', 'closed', 'failures', 0)
  redis.call('HDEL', KEYS[1], 'probe', 'probe_until', 'open_until')
  return {'closed', 'closed'}
end

return {state, 'none'}
