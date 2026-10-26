-- 仅释放已经在 MySQL 提交 REJECTED 的未建单预占。
-- KEYS[1] 库存，KEYS[2] 用户台账；ARGV[1] 用户，ARGV[2] 本次失败的订单号。
-- 返回 1 已归还，0 已释放/台账属于其他订单，2 库存已过期、仅清台账。
-- 比较、加库存、删台账一次执行；重复调用不会多加，也不删除后来的新预占。
if redis.call('HGET', KEYS[2], ARGV[1]) ~= ARGV[2] then return 0 end
if redis.call('EXISTS', KEYS[1]) == 1 then
    redis.call('INCR', KEYS[1])
    redis.call('HDEL', KEYS[2], ARGV[1])
    return 1
end
redis.call('HDEL', KEYS[2], ARGV[1])
return 2
