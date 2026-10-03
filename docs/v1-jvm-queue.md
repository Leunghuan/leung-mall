# v1 早期实现归档：从同步版到 JVM 队列版

> 归档日 **2026-10-03** ｜ 来源：[VoucherOrderServiceImpl.java:169-233](../src/main/java/com/hmdp/service/impl/VoucherOrderServiceImpl.java#L169-L233)（65 行注释代码）
>
> **用途**：博客《我用 JVM 阻塞队列做异步下单，然后踩了 4 个坑》的原始素材。
> **为什么另存而不是删掉**：这段被注释掉的代码是"我当时的真实思路"，它记录了一个演进过程。面试官更愿意听"我第一版怎么写的、为什么错、第二版怎么改"，而不是一个凭空完美的最终版。删掉它，这段故事就没证据了。

---

## 1. 三个阶段（这是本项目真实的演进路径）

| 阶段 | 形态 | 状态 | 关键特征 |
|---|---|---|---|
| **① 同步版** | 加锁 → 扣库存 → 落库，全在一个请求里 | 已注释（本文档归档） | Redisson `tryLock()` 无参；`AopContext.currentProxy()` 在方法内取 |
| **② Lua + JVM 阻塞队列** | Lua 四步原子预检 → `ArrayBlockingQueue` → 单线程消费 → Redisson 锁 → DB | **当前生效 = `v1-baseline`** | 请求快速返回订单号；异步落库 |
| **③ Kafka 事件总线** | 生产端 `acks=all` → 6 分区 → 消费端幂等 + 手动提交 | 第 2 周实现（v2） | 重启不丢单、可水平扩容、可对账 |

---

## 2. 注释代码原文里值得单独指出的 5 个细节

### ① 一个孤零零的 `*`（第 208 行）

```java
207:     }
208:     *
209:     /*@Transactional
```

第 169 行的 `/*` 其实**一直没有闭合**，所以第 208 行的 `*` 和第 209 行的 `/*@Transactional` 全都还在同一个注释块里。

- 这解释了为什么文件**能编译通过**（Java 不支持嵌套注释，第二个 `/*` 只是普通文本）
- 也说明这段代码是**手工逐段注释掉的**，不是一次整体注释——痕迹留在了文件里
- 第 233 行的 `*/` 闭合的其实是第 169 行那个注释块

> 归档时保留这个痕迹，比"清理干净"更有价值：它是"我在真实项目里做过迁移"的现场。

### ② `tryLock()` 无参 → 用户会收到一个**错误的提示**

```java
boolean isLock = redisLock.tryLock();    // 无参 = 不等待，抢不到立即返回 false
if (!isLock){
    return Result.fail("请勿重复下单");   // ⚠️ 提示词是错的
}
```

Redisson 的 `tryLock()` 不传参数时**不等待**：只要有并发，抢不到锁的用户就会看到"请勿重复下单"——**可他并没有重复下单，只是运气不好。**

对比当前 v1 版本（[:95](../src/main/java/com/hmdp/service/impl/VoucherOrderServiceImpl.java#L95)）已经改成了 `tryLock(5, TimeUnit.SECONDS)` 且日志写的是"获取下单锁失败，订单被丢弃"——**从"误导用户"变成"如实记录"，但新的问题出现了：订单真的被丢弃了**（见 [v1-facts.md](v1-facts.md) BUG-3a）。

### ③ `setVoucherId(orderId)` —— 一个写错字段名的历史证据

```java
226: voucherOrder.setVoucherId(orderId);   // 本意是 setId(orderId)
...
228: voucherOrder.setVoucherId(voucherId); // 覆盖了上一行，所以当时没被发现
```

这行直接对应 [v1-facts.md](v1-facts.md) 的 **BUG-4**：`setId` 从来没有被正确调用过。等到重写 v2 时整段被注释，`setId` 就彻底丢了——**于是返回给用户的订单号在数据库里不存在。**

> 一个写错的字段名，被下一行掩盖了两年，最终演变成一个"演示看不出来"的线上缺陷。这就是为什么归档比删除更有价值。

### ④ `AopContext.currentProxy()` 放在方法内部

```java
200: IVoucherOrderService iVoucherOrderService = (IVoucherOrderService) AopContext.currentProxy();
201: return iVoucherOrderService.createVoucher(voucherId, userId);
```

当前 v1 版本把它挪到了 `@PostConstruct`（[:67-73](../src/main/java/com/hmdp/service/impl/VoucherOrderServiceImpl.java#L67-L73)），并注释了理由：**消除"入队之后、代理赋值之前被消费者取走"的竞态**。

- 同步版：调用链是同一线程，方法内取代理**没问题**
- 队列版：消费在**另一个线程**，如果代理还在方法内才赋值，消费者可能拿到 null → **必须提前到启动时**
- **这个挪动的动机是"换架构带来的新约束"**——面试里讲这一句，比背"事务为什么会失效"强得多

### ⑤ `@Transactional` 打在 `createVoucher(Long, Long)` 上，靠代理调用生效

同步版的 `createVoucher` 是 `public` 且由 `iVoucherOrderService`（Spring 代理）调用，**所以事务是生效的**。这点当时做对了。

到了队列版，同样的思路被保留下来（[:103](../src/main/java/com/hmdp/service/impl/VoucherOrderServiceImpl.java#L103) 用 `iVoucherOrderService.createVoucher(voucherOrder)`）——**但第 2 周改成 Kafka 之后，这段代理逻辑会整体消失**：消费者是 Spring 管理的 Bean，直接注入 Service 调用，`@Transactional` 天然生效。

> **"设计让问题不复存在"** ——这是第 2 周最值得主动讲的一句话。

---

## 3. 从同步版到队列版：修了什么，又引入了什么

| 维度 | ① 同步版 | ② 队列版（v1-baseline） | 判断 |
|---|---|---|---|
| 接口响应时间 | 包含 DB 写入，慢 | 只做 Lua + 入队，快 | ✅ 改进了 |
| 数据库压力 | 每个请求一次事务 | 单线程削峰 | ✅ 改进了 |
| 抢锁失败 | 返回错误提示 | 静默丢弃订单 | ❌ **变差了** |
| 可观测性 | 同步返回结果 | 用户拿到订单号但可能永远不落库 | ❌ **变差了** |
| 重启影响 | 无 | **未落库订单全丢** | ❌ **引入新风险** |
| 事务边界 | 一个请求一个事务 | 跨线程，靠 `AopContext` 勉强维持 | ⚠️ 变复杂了 |

**这张表就是改造方案的立项依据**：队列版换来了吞吐，代价是**可靠性**——而第 2 周的 Kafka 改造，本质是**把"可靠性"这一列重新买回来**（手动提交位点 + 幂等表 + 重试 + 死信 + 对账）。

> 面试金句：**"第一版我用 JVM 队列换吞吐，第二版我用 Kafka 把可靠性买回来——两次改造的取舍方向是相反的，但都是对的。"**

---

## 4. 博客提纲（素材已齐）

**《我用 JVM 阻塞队列做异步下单，然后踩了 4 个坑》**

1. **起因**：秒杀接口响应慢，DB 被打满 → 用 `ArrayBlockingQueue` + 单线程消费削峰
2. **坑 1：队列在堆内存里** —— 重启/发布丢单。用户有订单号、DB 没记录。`1024*1024` 的容量上限也是假的（先 OOM 的还是堆）
3. **坑 2：单线程是天花板，而且多实例各消费各的** —— "我加了两台机器，为什么吞吐没变？"
4. **坑 3：抢锁失败静默丢弃** —— `log.warn` 之后 `return`，Redis 扣了、DB 没单，**而且无法对账**（因为订单号根本没落库，见 BUG-4）
5. **坑 4：事务与代理** —— `AopContext.currentProxy()` 为什么在队列版里必须挪到 `@PostConstruct`
6. **怎么改的**：Kafka + 幂等 + 重试 + 死信 + 对账（下一篇详述）
7. **取舍与代价**（这一节必须有）：JVM 队列不是"错"，它适合"丢了也无所谓"的场景；秒杀订单属于"一单都不能丢"，所以必须换成可持久化、可重放的消息中间件

> 每一篇都要有「取舍与代价」一节——**面试官区分"做过"和"抄过"，就看这一节。**
