-- 对账判定"这笔预占已经落不了库"时的回滚。
-- KEYS[1]=库存 key  KEYS[2]=台账 key  ARGV[1]=userId
-- 返回 1 = 库存已还，0 = 库存 key 已过期（只清台账）
--
-- 和 rollback_stock.lua 的唯一区别就是最后这个 HDEL，而且是必须的：
-- 回滚分支的条件（台账有、DB 没有、预占超 10 分钟）一旦成立就永远成立，
-- 台账不清的话每轮对账都会再 INCR 一次，库存每 5 分钟凭空涨一个。
if redis.call("EXISTS", KEYS[1]) == 1 then
    redis.call("INCR", KEYS[1])
    redis.call("HDEL", KEYS[2], ARGV[1])
    return 1
end
redis.call("HDEL", KEYS[2], ARGV[1])
return 0
