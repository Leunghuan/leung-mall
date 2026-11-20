-- 已建订单取消/全额退款后的归还，不能复用“未建单REJECTED预占”的清台账脚本。
-- KEYS：1库存，2用户->订单台账，3本订单归还标记。
-- ARGV：1用户号，2订单号，3归属指纹，4活动结束Unix毫秒。
-- 返回：1本次归还，0此前已处理，2活动已结束不再开放库存；异常保留数据库任务重试。
-- 按单Redis设计。订单号从头到尾是字符串，不能tonumber，避免大整数精度丢失。
local stockKey, ledgerKey, markerKey = KEYS[1], KEYS[2], KEYS[3]
local userId, orderId, fingerprint = ARGV[1], ARGV[2], ARGV[3]
local function keyType(key) return redis.call('TYPE', key).ok end
local markerType = keyType(markerKey)
if markerType ~= 'none' and markerType ~= 'string' then
    return redis.error_reply('INVALID_RELEASE_MARKER_TYPE')
end
local marker = redis.call('GET', markerKey)
if marker then
    if marker == fingerprint .. ':RETURNED' or marker == fingerprint .. ':ENDED' then return 0 end
    return redis.error_reply('RELEASE_MARKER_OWNER_MISMATCH')
end

local stockType, ledgerType = keyType(stockKey), keyType(ledgerKey)
local endAt = tonumber(ARGV[4])
if (stockType ~= 'none' and stockType ~= 'string') or
   (ledgerType ~= 'none' and ledgerType ~= 'hash') or not endAt or endAt <= 0 or
   not string.match(userId, '^%d+$') or not string.match(orderId, '^%d+$') or fingerprint == '' then
    return redis.error_reply('INVALID_RELEASE_INPUT_OR_KEY_TYPE')
end
local clock = redis.call('TIME')
local now = tonumber(clock[1]) * 1000 + math.floor(tonumber(clock[2]) / 1000)
if now >= endAt then
    -- 活动已经结束，无论库存key是否还在，都不再增加；保留台账，不重建售卖库存。
    redis.call('SET', markerKey, fingerprint .. ':ENDED')
    return 2
end
local stock = redis.call('GET', stockKey)
if not stock then return redis.error_reply('ACTIVE_STOCK_KEY_MISSING') end
-- 活动中台账缺失/属于另一订单时不猜测释放，更不能删掉后来预占的台账。
if redis.call('HGET', ledgerKey, userId) ~= orderId then
    return redis.error_reply('ACTIVE_LEDGER_ORDER_MISMATCH')
end
local canonical = stock == '0' or string.match(stock, '^[1-9]%d*$')
local count = tonumber(stock)
if not canonical or not count or count > 2147483646 then
    return redis.error_reply('INVALID_RELEASE_STOCK')
end
-- Lua原子执行不等于出错自动回滚。先验证，再写标记；INCR异常时显式撤掉本次标记。
-- 不设TTL：数据库回写失败后可能很晚才重投，过早过期会破坏幂等。
redis.call('SET', markerKey, fingerprint .. ':RETURNED')
local changed = redis.pcall('INCR', stockKey)
if type(changed) == 'table' and changed.err then
    redis.call('DEL', markerKey)
    return redis.error_reply('STOCK_RELEASE_INCREMENT_FAILED')
end
return 1
