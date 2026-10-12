-- KEYS[1] = seckill:stock:{voucherId}
-- KEYS[2] = seckill:order:{voucherId}
-- ARGV[1] = userId
-- ARGV[2] = orderId
-- ARGV[3] = orderKey 的 TTL（秒）
-- 返回：0 成功 / 1 库存不足 / 2 重复下单

local stockKey = KEYS[1]
local orderKey = KEYS[2]
local userId   = ARGV[1]
local orderId  = ARGV[2]
local ttl      = tonumber(ARGV[3])

-- 判库存。必须先判 key 存不存在，再比较大小。
-- 原来写的是 tonumber(redis.call("get", key)) <= 0：key 不存在时 get 返回 false，
-- tonumber(false) 得 nil，而 Lua 里 nil <= 0 会直接抛错。
-- 库存 key 的 TTL 只有 60 分钟且 incrby 不续期，所以秒杀开始满一小时后每个请求都会炸。
local stock = redis.call("GET", stockKey)
if (not stock) or (tonumber(stock) <= 0) then
    return 1
end

-- 判重复。orderKey 按 voucherId 拼，不是 userId ——
-- 原来拼 userId、member 也是 userId，等于"买过任意一张券就再也买不了第二张"。
-- 同时 Set 换 Hash：能按 userId 反查订单号，对账时不用回查 DB。
if redis.call("HEXISTS", orderKey, userId) == 1 then
    return 2
end

redis.call("DECR", stockKey)
redis.call("HSET", orderKey, userId, orderId)

-- 补 TTL。原来这个 key 永不过期，用户会被永久锁死。
-- 真正的最终约束是 DB 的唯一索引，所以这个 key 过期也不会真出现一人两单。
redis.call("EXPIRE", orderKey, ttl)
return 0
