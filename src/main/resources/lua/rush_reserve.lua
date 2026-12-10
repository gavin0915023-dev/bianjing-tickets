-- rush_reserve.lua
-- Atomic Redis reservation for flash-sale / high-concurrency rush booking.
-- KEYS[1] = stock:session:{sessionId}
-- KEYS[2] = idem:order:{userId}:{idempotencyKey}
-- KEYS[3] = resv:pending:{reservationToken}
-- KEYS[4] = resv:session_zset:{sessionId}
-- ARGV[1] = quantity
-- ARGV[2] = idemPayload (JSON with orderNo, reservationToken, status)
-- ARGV[3] = pendingPayload (JSON with orderNo, userId, sessionId, quantity, etc.)
-- ARGV[4] = zsetMember (reservationToken:quantity)
-- ARGV[5] = nowEpochMs
-- ARGV[6] = idemTtlSeconds
-- ARGV[7] = pendingTtlSeconds
--
-- Return array: {statusCode, value}
--   statusCode = 2  -> IDEMPOTENT_HIT, value = existing idemPayload
--   statusCode = -2 -> CACHE_MISS (caller must warm stock from MySQL under lock)
--   statusCode = -1 -> SOLD_OUT, value = currentStock
--   statusCode = 1  -> RESERVED, value = remainingStock

local existing = redis.call('GET', KEYS[2])
if existing then
    return {2, existing}
end

local stockStr = redis.call('GET', KEYS[1])
if not stockStr then
    return {-2, 'CACHE_MISS'}
end

local stock = tonumber(stockStr)
local qty = tonumber(ARGV[1])
if (not stock) or (not qty) or (qty <= 0) then
    return {-3, 'INVALID_ARGS'}
end

if stock < qty then
    return {-1, tostring(stock)}
end

local remaining = redis.call('DECRBY', KEYS[1], qty)
redis.call('SET', KEYS[2], ARGV[2], 'EX', tonumber(ARGV[6]))
redis.call('SET', KEYS[3], ARGV[3], 'EX', tonumber(ARGV[7]))
redis.call('ZADD', KEYS[4], tonumber(ARGV[5]), ARGV[4])
return {1, tostring(remaining)}
