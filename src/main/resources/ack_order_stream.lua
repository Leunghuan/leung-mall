-- 本 Stream 专供一个转投消费组使用；其他业务订阅 Kafka。
-- 确认后原子移除 PEL 和正文，避免 XACK 后宕机留下无限历史。
local acknowledged = redis.call('XACK', KEYS[1], ARGV[1], ARGV[2])
redis.call('XDEL', KEYS[1], ARGV[2])
return acknowledged
