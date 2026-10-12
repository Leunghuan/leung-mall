-- 取消订单时把库存还回去。KEYS[1] = seckill:stock:{voucherId}
-- 返回 1 = 已回滚，0 = key 已过期（什么都没做）
--
-- 必须先判 EXISTS：库存 key 有 TTL，过期后直接 INCR 会把它建成 1，凭空造出库存。
-- 这里不 HDEL 台账：uk_user_voucher 是永久约束，取消不等于恢复购买资格；
-- 删了台账，用户重试会通过 Lua 预检扣掉两边库存，再撞唯一键被当成重复消息 ack。
if redis.call("EXISTS", KEYS[1]) == 1 then
    redis.call("INCR", KEYS[1])
    return 1
end
return 0
