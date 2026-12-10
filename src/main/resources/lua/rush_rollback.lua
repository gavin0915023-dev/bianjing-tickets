-- rush_rollback.lua
-- Compensating atomic rollback when RabbitMQ publish fails or orphan reservation expires.
-- KEYS[1] = stock:session:{sessionId}
-- KEYS[2] = idem:order:{userId}:{idempotencyKey} (optional, empty string to skip)
-- KEYS[3] = resv:pending:{reservationToken}
-- KEYS[4] = resv:session_zset:{sessionId}
-- ARGV[1] = quantity
-- ARGV[2] = zsetMember (reservationToken:quantity)
-- ARGV[3] = maxTotalStock (cap so Redis never exceeds total_stock)
--
-- Returns 1 if rolled back (zset member existed), 0 if already cleaned/persisted (idempotent).

local removed = redis.call('ZREM', KEYS[4], ARGV[2])
if removed == 0 then
    return 0
end

redis.call('DEL', KEYS[3])
if KEYS[2] and KEYS[2] ~= '' then
    redis.call('DEL', KEYS[2])
end

local stockStr = redis.call('GET', KEYS[1])
if stockStr then
    local current = tonumber(stockStr)
    local qty = tonumber(ARGV[1])
    local cap = tonumber(ARGV[3])
    local nextStock = current + qty
    if cap and nextStock > cap then
        nextStock = cap
    end
    redis.call('SET', KEYS[1], tostring(nextStock))
end
return 1
