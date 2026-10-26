-- KEYS：1 库存，2 用户->订单台账，3 专用转投 Stream，4 本订单查询元数据。
-- ARGV：1 用户，2 订单，3 TTL 秒，4 券，5 traceId。
-- 返回：0 已受理，1 库存不足，2 重复预占；结构/执行错误直接报错。
-- 本轮按单 Redis 设计，不能宣称这些 key 已适配 Redis Cluster 同槽。
local stockKey, ledgerKey, streamKey, metaKey = KEYS[1], KEYS[2], KEYS[3], KEYS[4]
local userId, orderId, ttl, voucherId = ARGV[1], ARGV[2], tonumber(ARGV[3]), ARGV[4]
local function keyType(key)
    return redis.call('TYPE', key).ok
end
local ledgerType, streamType = keyType(ledgerKey), keyType(streamKey)
-- Lua 出错不会自动回滚先前写入，因此可预测的类型/参数错误必须在首次写入前拒绝。
if (ledgerType ~= 'none' and ledgerType ~= 'hash') or
   (streamType ~= 'none' and streamType ~= 'stream') or
   keyType(metaKey) ~= 'none' or not ttl or ttl < 1 or ttl ~= math.floor(ttl) then
    return redis.error_reply('INVALID_RESERVATION_KEYS_OR_TTL')
end
local stock = redis.call('GET', stockKey)
if not stock then return 1 end
local stockNumber = tonumber(stock)
if not stockNumber or stockNumber ~= math.floor(stockNumber) then
    return redis.error_reply('INVALID_STOCK')
end
if stockNumber <= 0 then return 1 end
if redis.call('HEXISTS', ledgerKey, userId) == 1 then return 2 end

-- Unix 毫秒不依赖 Java 时区；订单号作为字符串原样保存，避免大整数精度损失。
local clock = redis.call('TIME')
local reservedAt = string.format('%.0f', tonumber(clock[1]) * 1000 + math.floor(tonumber(clock[2]) / 1000))
local deducted = false
local ok, errorMessage = pcall(function()
    redis.call('DECR', stockKey)
    deducted = true
    redis.call('HSET', ledgerKey, userId, orderId)
    redis.call('EXPIRE', ledgerKey, ttl)
    redis.call('HSET', metaKey, 'orderId', orderId, 'userId', userId, 'voucherId', voucherId,
        'reservedAt', reservedAt, 'createTime', reservedAt, 'traceId', ARGV[5])
    redis.call('EXPIRE', metaKey, ttl)
    -- 不按长度裁剪，否则可能删除 Kafka 故障期间尚未转投的事件。
    redis.call('XADD', streamKey, '*', 'orderId', orderId, 'userId', userId,
        'voucherId', voucherId, 'reservedAt', reservedAt, 'createTime', reservedAt, 'traceId', ARGV[5])
end)
if not ok then
    -- 显式补偿已执行写入；这不是 Redis 自动事务回滚，也不是磁盘故障保证。
    if deducted then redis.call('INCR', stockKey) end
    redis.call('HDEL', ledgerKey, userId)
    redis.call('DEL', metaKey)
    return redis.error_reply('RESERVATION_WRITE_FAILED: ' .. tostring(errorMessage))
end
return 0
