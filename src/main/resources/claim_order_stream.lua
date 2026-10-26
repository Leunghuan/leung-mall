-- 标准 XCLAIM 命令；min-idle-time 在 Redis 服务端重新检查，避免抢走刚被其他实例认领的事件。
-- 使用脚本结果列表，兼容当前 Lettuce 与 Redisson Spring Data 适配器的差异。
return redis.call('XCLAIM', KEYS[1], ARGV[1], ARGV[2], ARGV[3], ARGV[4])
