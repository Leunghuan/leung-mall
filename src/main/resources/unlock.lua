
--比较线程标识是否与锁标识一致
if (redis.call("GET",KEYS[1]) == ARGV[1]) then
    --删除锁
    return redis.call("DEL",KEYS[1])
end
return 0;