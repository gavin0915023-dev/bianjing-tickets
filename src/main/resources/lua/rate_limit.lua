-- rate_limit.lua
-- Atomic fixed/sliding-burst token bucket rate limiter in Redis.
-- KEYS[1] = rl:{scope}:{key}
-- ARGV[1] = capacity (max burst tokens)
-- ARGV[2] = refillRatePerSec (tokens per second)
-- ARGV[3] = nowEpochMs
-- ARGV[4] = requestedTokens (default 1)
-- ARGV[5] = ttlSeconds
--
-- Returns {allowed (1 or 0), remainingTokensInt}

local capacity = tonumber(ARGV[1])
local rate = tonumber(ARGV[2])
local nowMs = tonumber(ARGV[3])
local requested = tonumber(ARGV[4])
local ttl = tonumber(ARGV[5])

local data = redis.call('HMGET', KEYS[1], 'tokens', 'ts')
local tokens = tonumber(data[1])
local lastTs = tonumber(data[2])

if not tokens or not lastTs then
    tokens = capacity
    lastTs = nowMs
else
    local elapsedSec = math.max(0, (nowMs - lastTs) / 1000.0)
    tokens = math.min(capacity, tokens + elapsedSec * rate)
    lastTs = nowMs
end

local allowed = 0
if tokens >= requested then
    tokens = tokens - requested
    allowed = 1
end

redis.call('HSET', KEYS[1], 'tokens', tostring(tokens), 'ts', tostring(lastTs))
redis.call('EXPIRE', KEYS[1], ttl)
return {allowed, math.floor(tokens)}
