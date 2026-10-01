-- 参数
local voucherId = ARGV[1]
local userId = ARGV[2]
--key
local stockKey = "seckill:stock:" .. voucherId
local orderKey = "seckill:order:" .. userId

--lua脚本业务
--判断库存是否充足
if (tonumber(redis.call("get",stockKey))<=0) then
    return 1;
end
--判断用户是否重复下单
if (tonumber(redis.call("sismember",orderKey,userId))==1) then
    return 2;
end
--库存充足并且未重复下单
--扣库存
redis.call("incrby",stockKey,-1)
--下单保存用户
redis.call("sadd",orderKey,userId)
return 0;
