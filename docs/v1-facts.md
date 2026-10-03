# v1 代码事实清单（冻结基线）

> 冻结日 **2026-10-03** ｜ 对照版本 `git tag v1-baseline` ｜ 对应第 1 周 D1–D5
>
> **纪律**：本文件只记录事实，**本周不修任何代码**。v1 必须保持原样——它是第 3 周 A/B/C/D 四组压测里 **A 组的对照组**。一旦改动，"改造前"这个基准就永久消失，所有"改造后提升 xx%"的说法都会失去依据。

---

## 0. 一句话结论

v1 的秒杀链路是：**Lua 四步原子预检 → JVM 阻塞队列 → 单线程消费 → Redisson 锁 → DB 落库**。

这条链路里有：

- **4 个真 Bug**（其中 2 个已用可运行测试实跑复现，见第 2 节）
- **4 个架构缺陷**（第 3 节）
- **5 处"写了但没接上"的资产**（第 4 节，去痕清单）
- **4 处做得比教程更好**（第 5 节，答辩证据，别改坏）

链路规模：70 个 Java 文件 / 2923 行，最大类 221 行。

---

## 1. 环境快照

| 项 | 值 |
|---|---|
| 宿主机 | Windows，JDK 1.8.0_202（`JAVA_HOME` 当前误指向 JDK21，需修） |
| 构建 | Maven 未独立安装（仅有 IDEA 内置 maven3）；本地仓库 `C:\My_App\LocalMaven` |
| MySQL | Ubuntu 虚拟机内，宿主机经 SSH 隧道映射到 `127.0.0.1:3307` |
| Redis | Ubuntu 虚拟机内，宿主机经 SSH 隧道映射到 `127.0.0.1:6380` |
| Spring Boot | **2.3.12.RELEASE**（不是 2.7.18） |
| 依赖 | Redisson 3.17.7 已引入且**已在订单链路使用**；无 Kafka 依赖；两个本地仓库均无 `spring-kafka` |
| 工具 | LuaForWindows 5.1（`C:\My_App\LuaForWindows\5.1\lua.exe`）、Another Redis Desktop Manager 1.5.5、无 Docker、无 WSL |

> ⚠️ 环境层面最重要的修正：**DB/Redis 在虚拟机内，压测不能走 SSH 隧道**。详见 [env-setup.md](env-setup.md) 第 4 节。

---

## 2. 三个真 Bug

### BUG-1 🔴🔴 `seckill.lua` 把"一人一单"写成了"一人一生一单"

**位置**：[seckill.lua:5-6](../src/main/resources/seckill.lua#L5-L6)、[:14](../src/main/resources/seckill.lua#L14)、[:21](../src/main/resources/seckill.lua#L21)

```lua
local stockKey = "seckill:stock:" .. voucherId
local orderKey = "seckill:order:" .. userId        -- ⚠️ 这里应该是 voucherId
...
if (tonumber(redis.call("sismember",orderKey,userId))==1) then return 2 end
...
redis.call("sadd",orderKey,userId)
```

`orderKey` 用 `userId` 拼接，member 又是 `userId`，所以**每个用户的 Set 里最多只有一个元素，永远等于他自己**。

**推演**：

| 步骤 | 用户 1010 的动作 | Redis 状态 | 脚本返回 |
|---|---|---|---|
| 1 | 购买券 A | 建 `seckill:order:1010` = {1010} | 0 ✅ |
| 2 | 购买**券 B**（完全不同的券） | `SISMEMBER seckill:order:1010 1010` = 1 | **2 ❌ "请勿重复下单"** |

**影响**：任何用户只要买过任意一张券，就再也买不了第二张券。演示时通常只测一张券，所以**测不出来；上线第一天就炸**。

**实跑复现证据**（`docs/lua-tests/seckill_v1_spec.lua`，无需启动 Redis）：

```
== Case 2: one user buys TWO DIFFERENT vouchers ==
  buy voucher#1 -> ret=0   sismember seckill:order:1010 1010
  buy voucher#2 -> ret=2   sismember seckill:order:1010 1010
  orderKey used by 2nd call: seckill:order:1010
```

日志直接暴露了第二次调用用的 key 是 `seckill:order:1010`（按用户），而不是 `seckill:order:2`（按券）。

**对照组验证**（同一测试脚本 Case 3，把 `orderKey` 换成按 `voucherId`）：两张券都能买、真正的重复下单仍被拦截、库存正确递减——**7 项断言全过**。

---

### BUG-2 🔴🔴 库存 key 不存在时脚本直接抛错（而且是**定时**发生，不是边缘情况）

**位置**：[seckill.lua:10](../src/main/resources/seckill.lua#L10)

```lua
if (tonumber(redis.call("get",stockKey))<=0) then
```

**根因**：Redis 的 nil bulk reply 在 Lua 里返回的是 **`false`**（不是 `nil`）。`tonumber(false)` → `nil`，而 `nil <= 0` 在 Lua 中直接抛错。

**实跑复现证据**：

```
== Case 1: stock key missing (not warmed up) ==
  real script -> ok=false ret=seckill:10: attempt to compare nil with number
```

注意错误信息里的 `seckill:10`——脚本名 + **第 10 行**，定位精确。

**为什么说它是定时炸弹**：库存 key 是在建券时写入的，TTL 只有 **60 分钟**：

```java
// VoucherServiceImpl.java:56-57
stringRedisTemplate.opsForValue().set(
        RedisConstants.SECKILL_STOCK_KEY + voucher.getId(),
        voucher.getStock().toString(),
        RedisConstants.SECKILL_STOCK_TTL,   // = 60L
        TimeUnit.MINUTES);                  // → 60 分钟
```

而 `incrby` **不会重置 TTL**。所以：

> 秒杀活动开始满 60 分钟后，库存 key 自动过期消失 → 之后**每一个**下单请求都走 `get` 返回 false 的分支 → 抛错 → 接口 500。

**这是"到点必炸"，不是"可能不炸"。** 修复只需一行：先判存在再比较。

---

### BUG-3 🔴 Redis 预占成功后落库失败，**不回滚**

**位置**（三条静默返回路径）：

| # | 位置 | 场景 | 后果 |
|---|---|---|---|
| a | [VoucherOrderServiceImpl.java:97-100](../src/main/java/com/hmdp/service/impl/VoucherOrderServiceImpl.java#L97-L100) | 消费线程抢 Redisson 锁失败 | `log.warn` + `return`，订单丢弃 |
| b | [VoucherOrderServiceImpl.java:151-154](../src/main/java/com/hmdp/service/impl/VoucherOrderServiceImpl.java#L151-L154) | DB 里已有该用户该券的订单 | `return`，不落库 |
| c | [VoucherOrderServiceImpl.java:162-165](../src/main/java/com/hmdp/service/impl/VoucherOrderServiceImpl.java#L162-L165) | DB 库存不足（乐观锁扣减失败） | `return`，不落库 |

三条路径的**共同问题**：Redis 侧已经完成了 `DECR 库存` + `SADD 下单用户`，而 DB 侧什么都没发生，**且 Redis 侧不做任何回滚**。

**推演后果**：

1. 券少卖一张（Redis 库存减了，DB 库存没动）
2. 该用户的 `seckill:order:*` 记录已经写死，且（见下）**没有 TTL**
3. **DB 里查不到任何痕迹**——用户投诉"我下单了但没订单"，你只能看到 Redis 里一个孤零零的记录

> **这就是"对账 Job"存在的唯一理由**，也是简历上"预占/落库差异率降到 0"这句话的真正出处。第 2 周设计对账时，对账口径必须能覆盖这三条路径——只对账"消息发送失败"是不够的。

---

---

### BUG-4 🔴🔴 返回给用户的订单号，在数据库里**不存在**

这个 Bug 没有异常、没有日志、演示时看不出来——**只有拿返回的订单号回数据库查，才会露出来**。

**位置**：

- [VoucherOrder.java:32-33](../src/main/java/com/hmdp/entity/VoucherOrder.java#L32-L33)：`@TableId(value = "id", type = IdType.INPUT)` —— 主键**由业务代码赋值**，MyBatis-Plus 不会自动生成
- [VoucherOrderServiceImpl.java:136-142](../src/main/java/com/hmdp/service/impl/VoucherOrderServiceImpl.java#L136-L142)：生成了 `orderId` 并返回给前端，但对象上只设了 `userId` 和 `voucherId` —— **`setId(orderId)` 从头到尾没有被调用过**

```java
VoucherOrder voucherOrder = new VoucherOrder();
long orderId = redisIdWorker.nextId("order");   // ① 生成订单号
voucherOrder.setUserId(userId);
voucherOrder.setVoucherId(voucherId);           // ② ❌ 没有 setId(orderId)
orderTasks.add(voucherOrder);
return Result.ok(orderId);                      // ③ 把这个号返回给用户
```

**推演**：

| 步骤 | 发生什么 |
|---|---|
| 1 | `RedisIdWorker` 生成 `orderId`（例如 `1761234567890123456`），**返回给用户** |
| 2 | 入队的 `VoucherOrder.id` = **null** |
| 3 | 消费端 `save(voucherOrder)`：`IdType.INPUT` + id 为 null → MyBatis-Plus 默认字段策略为 `NOT_NULL`，生成的 INSERT **不含 id 列** |
| 4 | 而表定义写的是 `id bigint(20) NOT NULL` 且**没有 `AUTO_INCREMENT`**（[hmdp.sql:1267](../src/main/resources/db/hmdp.sql#L1267)）→ 见下方"⚠️ 待实测确认" |

### ⚠️ 待实测确认：这一条可能比"订单号不一致"严重得多

表定义实测（[hmdp.sql:1266-1278](../src/main/resources/db/hmdp.sql#L1266-L1278)）：

```sql
`id` bigint(20) NOT NULL COMMENT '主键',     -- ← 没有 AUTO_INCREMENT
...
PRIMARY KEY (`id`) USING BTREE
```

INSERT 不含 id 列，而 id 是 `NOT NULL` 且无默认值，于是结果取决于 `sql_mode`：

| sql_mode | MySQL 行为 | 秒杀的实际后果 |
|---|---|---|
| 严格模式（**5.7 / 8.0 的默认值**） | 报错 `1364 Field 'id' doesn't have a default value` | **订单全部落库失败**；异常被消费线程的 `catch` 吞掉（[:83-85](../src/main/java/com/hmdp/service/impl/VoucherOrderServiceImpl.java#L83-L85)），日志刷"处理订单异常" |
| 非严格模式 | 用隐式默认值插入 `id = 0` | 第一条成功，**第二条起主键冲突** |

**两种情况下 v1 的秒杀落库都是坏的**——这比"订单号不一致"严重一级。

**为什么你当初没发现**：接口在 Redis 扣完库存后就 `return Result.ok(orderId)` 了，前端拿到订单号就显示成功；**落库失败只体现在服务端日志里的一行 ERROR**。这正是"异步化之后，用户看到的成功与系统真实状态脱钩"的典型案例——也是第 2 周必须上对账的又一个理由。

**D2 连上数据库后立刻验证（两条 SQL）**：

```sql
SHOW CREATE TABLE tb_voucher_order;   -- 看 id 后面有没有 AUTO_INCREMENT
SELECT COUNT(*) FROM tb_voucher_order; -- 有没有成功落库过的秒杀订单
```

结果填进 `docs/week1-review.md`，据此给出 BUG-4 的最终结论。

**后果（三条，一条比一条严重）**：

1. 任何"根据订单号查订单"的接口都查不到东西
2. **v1 从原理上无法对账**——Redis 预占记录和 DB 记录之间**没有共同键**。这比"没有对账 Job"更根本
3. 第 2 周 v2 的幂等键设计（`orderId` 同时作幂等键 + DB 主键 + Redis Hash 的 value）**必须显式补上 `setId(msg.getOrderId())`**，否则整个对账设计从根上失效

**历史证据**（这段"考古"很说明问题）：

65 行注释代码的 [:226](../src/main/java/com/hmdp/service/impl/VoucherOrderServiceImpl.java#L226) 写的是：

```java
voucherOrder.setVoucherId(orderId);   // 本意显然是 setId(orderId)，字段名写错了
```

紧接着 [:228](../src/main/java/com/hmdp/service/impl/VoucherOrderServiceImpl.java#L228) 又用正确的 `setVoucherId(voucherId)` 覆盖了它。所以：

- 这个字段写错**当时没造成可见后果**（被下一行覆盖了）
- 也**没有编译错误**（`setVoucherId` 确实存在，只是语义错了）
- 等到重写 v2（Lua + 阻塞队列）时整段被注释掉——**`setId` 也就跟着一起消失了**

> **这条是"链路必须端到端走一遍"的最好教材**：单测、启动、演示全都发现不了它。面试时讲这个 Bug，比讲任何性能优化都更能证明"我真的把这条链路走通了"。

**关于 `Set` 换 `Hash` 的最硬理由**：原方案里"Set 换 Hash"讲的是"能按 userId 反查订单号"。现在有了 BUG-4，理由升级为——**Hash 里存的 `orderId` 必须与 DB 主键是同一个值，对账才有意义；而 v1 连这个前提都不成立**。所以第 2 周的顺序必须是：先 `setId`（让订单号真实落库）→ 再换 Hash 存台账 → 才对得上账。

---

## 3. 四个架构缺陷

| # | 缺陷 | 位置 | 后果 |
|---|---|---|---|
| 1 | 队列是 **JVM 堆内** `ArrayBlockingQueue(1024*1024)` | [VoucherOrderServiceImpl.java:63](../src/main/java/com/hmdp/service/impl/VoucherOrderServiceImpl.java#L63) | 重启/发布 → 未落库订单**全丢**；用户拿得到订单号却查不到单 |
| 2 | 消费端 `newSingleThreadExecutor()` | [:64](../src/main/java/com/hmdp/service/impl/VoucherOrderServiceImpl.java#L64) | 单线程 = 吞吐天花板；多实例各自消费自己的队列 → **无法水平扩容** |
| 3 | 抢锁失败静默丢弃 | [:97-100](../src/main/java/com/hmdp/service/impl/VoucherOrderServiceImpl.java#L97-L100) | 见 BUG-3a |
| 4 | `tb_voucher_order` **无 `(user_id, voucher_id)` 唯一索引** | [hmdp.sql:1266-1277](../src/main/resources/db/hmdp.sql#L1266-L1277) | "一人一单"在 DB 层**没有任何最终约束**，仅靠 [:150](../src/main/java/com/hmdp/service/impl/VoucherOrderServiceImpl.java#L150) 的 `count()` 查询兜着。并发/重复消费下会真的插出两条订单 |

**关于第 4 条**：`count()` 查询是"乐观判断"，不是"最终约束"。一旦引入 Kafka（at-least-once），重复消费是**必然**发生的，此时唯一索引就是最后一道闸门。**这一条必须在第 2 周 DDL 里补上，且消费端要把 `DuplicateKeyException` 当正常分支处理，不能当异常上报。**

---

## 4. 五处"写了但没接上"的资产（去痕清单）

这些是面试官读代码时最容易扣分的地方——**写了却没用到，比不写更显眼**。

| # | 资产 | 位置 | 现状 |
|---|---|---|---|
| 1 | `RedisLock`（49 行，实现 `ILock`） | [RedisLock.java:11](../src/main/java/com/hmdp/utils/RedisLock.java#L11) | **全项目零引用**，只出现在 [:188](../src/main/java/com/hmdp/service/impl/VoucherOrderServiceImpl.java#L188) 的一行注释里 → 死代码 |
| 2 | `ILock` 接口 | [ILock.java](../src/main/java/com/hmdp/utils/ILock.java) | 只被 `RedisLock` 实现，随 1 一起悬空 |
| 3 | `RedisData`（逻辑过期包装类） | [RedisData.java:8](../src/main/java/com/hmdp/utils/RedisData.java#L8) | **无任何业务引用**——逻辑过期方案写了，但没在任何查询里用起来 |
| 4 | `ShopServiceImpl` 自己的私有 `tryLock/unlock` | [ShopServiceImpl.java:99-113](../src/main/java/com/hmdp/service/impl/ShopServiceImpl.java#L99-L113) | 与 1 功能重复：项目里其实有**四份**锁实现（ILock / RedisLock / ShopServiceImpl 私有 / Redisson），见第 6 节 |
| 5 | 65 行注释代码 | [VoucherOrderServiceImpl.java:169-233](../src/main/java/com/hmdp/service/impl/VoucherOrderServiceImpl.java#L169-L233) | 早期同步版秒杀实现，已归档到 [v1-jvm-queue.md](v1-jvm-queue.md) |

**附加发现（第 4 份清单里最隐蔽的一条）**：`orderKey`（`seckill:order:<userId>` 那个 Set）**从未设置过 TTL**。脚本里只有 `sadd`，没有 `expire`。所以：

- 每个下过单的用户，在 Redis 里留下一个**永不过期**的 key
- 结合 BUG-1，这个 key 等于把用户**永久锁死**在"已下单"状态
- 内存随下单用户数线性增长，且没有任何清理机制

> 第 2 周修脚本时 `EXPIRE orderKey ttl` 这一行不能少——**知道它为什么必须加，比加上它更重要。**

---

## 5. 四处做得比教程更好（答辩证据，别改坏）

| # | 位置 | 做对了什么 | 面试怎么用 |
|---|---|---|---|
| 1 | [VoucherOrderServiceImpl.java:67-73](../src/main/java/com/hmdp/service/impl/VoucherOrderServiceImpl.java#L67-L73) | `AopContext.currentProxy()` 放在 `@PostConstruct`，且注释写明了"消除入队后、代理赋值前被消费者取走的竞态" | 主动讲"我思考过代理失效和初始化竞态"。**第 2 周改成 Kafka 后这段会整体消失**——这本身就是"设计让问题不复存在"的素材 |
| 2 | [ShopServiceImpl.java:85-88](../src/main/java/com/hmdp/service/impl/ShopServiceImpl.java#L85-L88) | `catch InterruptedException` 后恢复中断标记再抛 | 细节题：很多人直接 `throw new RuntimeException(e)` 把中断信号吞了 |
| 3 | [ShopServiceImpl.java:46-52](../src/main/java/com/hmdp/service/impl/ShopServiceImpl.java#L46-L52)、[:109-113](../src/main/java/com/hmdp/service/impl/ShopServiceImpl.java#L109-L113) | 释放锁用 Lua 把"比较持有者 + 删除"合成原子操作，并注释了"GET 之后 DEL 之前锁可能过期"的窗口 | 直接对应"你的锁为什么要用 Lua 释放"这道必问题 |
| 4 | [ShopServiceImpl.java:56-84](../src/main/java/com/hmdp/service/impl/ShopServiceImpl.java#L56-L84) | 缓存三件套齐全：空值缓存（防穿透）+ 随机 TTL（防雪崩）+ 互斥锁 + 双重检查（防击穿） | 第 2 周把它抽成 `@CacheGavin` 注解的原料 |

**另有** [RedisDataInitializer.java](../src/main/java/com/hmdp/config/RedisDataInitializer.java)（67 行，未提交的新文件）：GEO 坐标预热，`ApplicationRunner` + 幂等 + 自带 TTL + `try/catch` 兜底（"导入失败不该让应用起不来"）。javadoc 写法（"为什么需要它 / 为什么做成幂等"）与项目其余部分风格明显不同——**可作为"我在有意识地做工程化"的证据**。

---

## 6. 项目里的四份锁实现（第 2 周 L3 的起点）

| 实现 | 位置 | 是否在用 | 特性 |
|---|---|---|---|
| `ILock` 接口 | [ILock.java](../src/main/java/com/hmdp/utils/ILock.java) | 仅被下面那个实现 | `tryLock(timeout)` / `unlock()` |
| `RedisLock` | [RedisLock.java](../src/main/java/com/hmdp/utils/RedisLock.java) | ❌ **零引用** | `setIfAbsent` + UUID；**不可重入、无续期**；`ID_PREFIX` 是类加载期静态 UUID |
| `ShopServiceImpl` 私有锁 | [ShopServiceImpl.java:99-113](../src/main/java/com/hmdp/service/impl/ShopServiceImpl.java#L99-L113) | ✅ 缓存重建在用 | 功能与 `RedisLock` 重复，但 `unlock` 用 Lua 保证了原子性 |
| Redisson `RLock` | [VoucherOrderServiceImpl.java:93-95](../src/main/java/com/hmdp/service/impl/VoucherOrderServiceImpl.java#L93-L95) | ✅ 订单链路在用 | `tryLock(5, TimeUnit.SECONDS)`——**未传 leaseTime，因此默认启用看门狗续期** |

### 这直接改写了原改造方案的 L3 叙事

原方案打算讲"Redisson 不够好，所以我手写 MiniRedissonLock"。**这个叙事会被问穿**——因为项目里 Redisson 本来就在用，而且用对了。

**建议改成**（且这句话在面试里更值钱）：

> "同一个项目里我有两种锁，是按**临界区长度**选的：缓存重建的临界区是毫秒级，用轻量自研锁（`setIfAbsent` + Lua 释放）就够了，不必引入 Redisson 那一整套看门狗和 Lua 调用；而订单落库的临界区包着一个事务，随时可能超时，所以用 Redisson，靠它的看门狗自动续期。
>
> 我第一版确实写了 `RedisLock` 但没用上（死代码），后来盘点时发现的——这也说明**写了的代码得有人调用才算数**。"

**待办（第 2 周）**：这四份必须收敛成明确的两条路径，并产出 `docs/lock-design.md` 说明取舍。

---

## 7. 与《后端项目改造方案》的冲突点（第 2 周开工前必读）

| # | 方案原文 | 实测事实 | 必须做的调整 |
|---|---|---|---|
| 1 | Spring Boot 2.7.18；用 `DefaultErrorHandler` + `ExponentialBackOffWithMaxRetries` | **2.3.12.RELEASE**（[pom.xml:8](../pom.xml#L8)）。本地仓库 POM 实测：`spring-kafka **2.5.14.RELEASE**`、`Spring Framework **5.2.15**`、`kafka-clients **2.5.1**` | ⚠️ **原方案 3.5 节⑤那段代码一行都编译不过**：<br>① `DefaultErrorHandler` 是 spring-kafka **2.8+** 才有 → 只能用 `SeekToCurrentErrorHandler`<br>② `ExponentialBackOffWithMaxRetries` 是 Spring **5.3+** 才有 → 只能用 `ExponentialBackOff` / `FixedBackOff`，重试次数由 handler 的 `maxFailures` 控制<br>③ `TopicBuilder`（2.3+）保守起见换成 `new NewTopic(name, partitions, replicas)`<br>详见 [l1-checklist.md](l1-checklist.md) 第 0 节 |
| 2 | "引入 Redisson" | **已引入且已使用** | L3 叙事按第 6 节改写 |
| 3 | "配 Maven" | Maven 未独立安装，且存在两个本地仓库 | 必须把 localRepository 指向 `C:\My_App\LocalMaven`；**两个仓库都没有 spring-kafka，第 2 周必然联网** |
| 4 | "环境：JDK 1.8" | `JAVA_HOME` 指向 **JDK21** | D2 第一件事就是 `setx JAVA_HOME "C:\My_App\JDK8"` |
| 5 | "装 Docker + 起 Kafka" | **无 WSL**，Docker Desktop 装不了；机器有 VirtualBox/VMware | 本周不装 Docker。Kafka 建议直接用 Windows 原生包 + KRaft 模式（免 ZooKeeper），或用虚拟机内 Docker |
| 6 | 压测"在本机原生环境做" | DB/Redis 在虚拟机内，走 SSH 隧道 | 见 [env-setup.md](env-setup.md) 第 4 节：改用桥接直连或 NAT 转发，并记录环境快照 |
| 7 | 对账 Job 针对"消息发送失败" | 还有 BUG-3 的三条**静默 return** 路径 | 对账口径必须覆盖这四条链路 |

---

## 8. 第 2 周开工前的决策清单

- [ ] **DDL 先行**：`(user_id, voucher_id)` 唯一索引 + 订单状态字段 + 幂等表 + 死信表（唯一索引是 BUG-1/BUG-3 之外的最后一道闸门）
- [ ] **订单号必须先落库**：v2 的 `doCreateOrder` 里显式 `setId(msg.getOrderId())`，让"幂等键 = DB 主键 = Redis 台账 value"是同一个值——否则对账从根上失效（BUG-4）
- [ ] **spring-kafka 版本策略**：沿用 Boot 2.3.12 管理的 2.5.x（`SeekToCurrentErrorHandler`），还是手动指定 2.8.x（可用 `DefaultErrorHandler`）——**先做一次最小 demo 验证，再决定**
- [ ] **锁的收敛方案**：四份 → 两份，并写 `docs/lock-design.md`
- [ ] **对账口径**：覆盖 BUG-3 的三条路径 + 消息发送失败
- [ ] **压测环境**：先解决 SSH 隧道问题，否则第 3 周的数字不可信

---

## 附：如何复现本文件中的证据

```powershell
# 无需启动 Redis / MySQL，用 LuaForWindows 直接跑
& 'C:\My_App\LuaForWindows\5.1\lua.exe' `
  'docs\lua-tests\seckill_v1_spec.lua' `
  'src\main\resources\seckill.lua'
```

期望输出：`7 checks, 1 failed`，其中失败的正是 BUG-1（用例 2），用例 1 打印出 BUG-2 的崩溃信息与行号。
