-- 读登录态 + 续期，合并为一次 Redis 往返（原来 HGETALL + EXPIRE 两次）
-- KEYS[1] = login:token:<token>
-- ARGV[1] = TTL 秒数
-- 返回 id；key 不存在或没有 id 字段返回 false

local key = KEYS[1]
local ttl = tonumber(ARGV[1])

local id = redis.call("HGET", key, "id")
if (not id) then
    return false
end

redis.call("EXPIRE", key, ttl)
return id
