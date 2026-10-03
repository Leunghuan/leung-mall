--[[
  seckill_v1_spec.lua —— v1 seckill.lua 缺陷复现测试（无需启动 Redis）

  原理：mock 掉全局 redis.call 与 ARGV，直接把真实的 seckill.lua 源码 loadstring 进来跑。
  运行：lua.exe docs\lua-tests\seckill_v1_spec.lua [seckill.lua 的路径]

  输出刻意使用英文，避免 Windows 控制台 GBK 编码下中文乱码。
]]

local SECKILL_LUA = arg[1] or "hm-dianping/src/main/resources/seckill.lua"

local total, failed = 0, 0

-- ---------------------------------------------------------------- mock Redis
-- 关键点：Redis 的 nil bulk reply 在 Lua 里是 false，不是 nil。
-- 这正是 v1 第 10 行崩溃的根因，mock 必须如实还原这个语义。
local function newRedis(store, log)
  return {
    call = function(cmd, key, arg)
      cmd = string.lower(cmd)
      log[#log + 1] = cmd .. " " .. tostring(key) ..
                     (arg ~= nil and (" " .. tostring(arg)) or "")
      if cmd == "get" then
        local v = store[key]
        if v == nil then return false end        -- ★ nil bulk reply -> false
        return v
      elseif cmd == "incrby" then
        local cur = (tonumber(store[key]) or 0) + tonumber(arg)
        store[key] = tostring(cur)
        return cur
      elseif cmd == "sismember" then
        local s = store[key]
        if s ~= nil and s[arg] then return 1 end
        return 0
      elseif cmd == "sadd" then
        store[key] = store[key] or {}
        store[key][arg] = true
        return 1
      end
      error("mock: unsupported command -> " .. cmd)
    end
  }
end

local function readSource(path)
  local f = assert(io.open(path, "r"), "cannot open: " .. path)
  local src = f:read("*a")
  f:close()
  return src
end

local REAL_SRC = readSource(SECKILL_LUA)

-- 执行一段 lua 源码（模拟一次 EVAL），返回 ok, ret, log
local function eval(src, store, voucherId, userId)
  local log = {}
  redis = newRedis(store, log)                   -- 全局，脚本内部直接引用
  ARGV  = { tostring(voucherId), tostring(userId) }
  local chunk = assert(loadstring(src, "@seckill"))
  local ok, ret = pcall(chunk)
  return ok, ret, log
end

local function check(name, cond, detail)
  total = total + 1
  if cond then
    print(string.format("  [PASS] %s", name))
  else
    failed = failed + 1
    print(string.format("  [FAIL] %s", name))
    if detail then print("         " .. detail) end
  end
end

-- ================================================================ 用例 1
-- 库存 key 不存在（例如活动未预热 / 券已过期被清理）
-- 期望：明确返回 1（库存不足）
-- 实际：tonumber(false)=nil，nil<=0 直接抛错，接口 500
print("")
print("== Case 1: stock key missing (not warmed up) ==")
do
  local store = {}
  local ok, ret = eval(REAL_SRC, store, 1, 1010)
  print(string.format("  real script -> ok=%s ret=%s", tostring(ok), tostring(ret)))
  check("BUG-2 reproduced: v1 CRASHES instead of returning 1", ok == false,
        "script unexpectedly returned " .. tostring(ret) .. " (no crash)")
end

-- ================================================================ 用例 2
-- 核心业务：同一个用户先后购买两张不同的券
-- 期望：两次都返回 0（都能下单）
-- 实际：第二次返回 2（"请勿重复下单"）——一人一单被写成了"一人一生一单"
print("")
print("== Case 2: one user buys TWO DIFFERENT vouchers ==")
do
  local store = { ["seckill:stock:1"] = "10", ["seckill:stock:2"] = "10" }
  local ok1, ret1, log1 = eval(REAL_SRC, store, 1, 1010)
  local ok2, ret2, log2 = eval(REAL_SRC, store, 2, 1010)
  print(string.format("  buy voucher#1 -> ret=%s   %s", tostring(ret1), log1[2] or ""))
  print(string.format("  buy voucher#2 -> ret=%s   %s", tostring(ret2), log2[2] or ""))
  print(string.format("  orderKey used by 2nd call: %s", (log2[2] or ""):match("^%S+%s+(%S+)")))
  check("first purchase succeeds (ret=0)", ret1 == 0, "got " .. tostring(ret1))
  check("second purchase ALSO succeeds (ret=0)", ret2 == 0,
        "BUG-1 reproduced: got " .. tostring(ret2) ..
        " (orderKey is keyed by userId, not voucherId)")
end

-- ================================================================ 用例 3
-- 对照组：把 orderKey 换成按 voucherId 维度，同样场景应两次都成功
print("")
print("== Case 3: control group - orderKey keyed by voucherId ==")
do
  local FIXED_SRC = [[
local voucherId = ARGV[1]
local userId = ARGV[2]
local stockKey = "seckill:stock:" .. voucherId
local orderKey = "seckill:order:" .. voucherId
local stock = redis.call("get", stockKey)
if (not stock) or (tonumber(stock) <= 0) then return 1 end
if (tonumber(redis.call("sismember", orderKey, userId)) == 1) then return 2 end
redis.call("incrby", stockKey, -1)
redis.call("sadd", orderKey, userId)
return 0
]]
  local store = { ["seckill:stock:1"] = "10", ["seckill:stock:2"] = "10" }
  local _, ret1, log1 = eval(FIXED_SRC, store, 1, 1010)
  local _, ret2, log2 = eval(FIXED_SRC, store, 2, 1010)
  local _, ret3 = eval(FIXED_SRC, store, 1, 1010)   -- same user, same voucher again
  print(string.format("  buy voucher#1 -> ret=%s   %s", tostring(ret1), log1[2] or ""))
  print(string.format("  buy voucher#2 -> ret=%s   %s", tostring(ret2), log2[2] or ""))
  print(string.format("  buy voucher#1 again -> ret=%s (expect 2)", tostring(ret3)))
  check("buying voucher#1 succeeds", ret1 == 0, "got " .. tostring(ret1))
  check("both vouchers purchasable (ret=0,0)", ret1 == 0 and ret2 == 0)
  check("real duplicate still blocked (ret=2)", ret3 == 2,
        "got " .. tostring(ret3) .. " - one-man-one-order must still hold")
  check("stock decremented correctly", store["seckill:stock:1"] == "9" and
        store["seckill:stock:2"] == "9",
        "stock1=" .. tostring(store["seckill:stock:1"]) ..
        " stock2=" .. tostring(store["seckill:stock:2"]))
end

-- ================================================================ 汇总
print("")
print(string.format("== SUMMARY: %d checks, %d failed ==", total, failed))
if failed > 0 then
  print("BUG-1 (orderKey keyed by userId) and BUG-2 (nil comparison) confirmed.")
  os.exit(1)
else
  print("All checks passed.")
  os.exit(0)
end
