-- stock_restore_capped.lua
-- Safely restores Redis stock after cancel/expire/refund while capping at total_stock.
-- KEYS[1] = stock:session:{sessionId}
-- ARGV[1] = quantity
-- ARGV[2] = totalStockCap

local stockStr = redis.call('GET', KEYS[1])
if not stockStr then
    return -1
end

local current = tonumber(stockStr)
local qty = tonumber(ARGV[1])
local cap = tonumber(ARGV[2])
local nextStock = current + qty
if cap and nextStock > cap then
    nextStock = cap
end
redis.call('SET', KEYS[1], tostring(nextStock))
return nextStock
