# L1 施工清单：Kafka 异步下单改造（第 2 周 10/10 – 10/16）

> **本清单已按 v1 的真实依赖版本修正。原《改造方案》第 3 节的代码直接照抄会编译不过**——原因见第 0 节。
>
> 前置：[v1-facts.md](v1-facts.md)（4 个 Bug 与整改要求）、[sql/V2__l1_ddl.sql](sql/V2__l1_ddl.sql)（DDL）

---

## 0. 版本事实（决定代码怎么写，别再猜）

从本地仓库 `C:\My_App\LocalMaven\...\spring-boot-dependencies-2.3.12.RELEASE.pom` 实测：

| 组件 | 版本 | POM 行号 |
|---|---|---|
| Spring Boot | 2.3.12.RELEASE | [pom.xml:8](../pom.xml#L8) |
| **spring-kafka** | **2.5.14.RELEASE** | 第 205 行 |
| **Spring Framework** | **5.2.15.RELEASE** | 第 202 行 |
| **kafka-clients** | **2.5.1** | 第 134 行 |
| spring-retry | 1.2.5.RELEASE | 第 208 行 |
| Redisson | 3.17.7（已是依赖） | [pom.xml:85-88](../pom.xml#L85-L88) |

### 因此，原方案这三段代码必须改

| 原方案写法 | 为什么不行 | 改成 |
|---|---|---|
| `new DefaultErrorHandler(recoverer, backOff)` | `DefaultErrorHandler` 是 spring-kafka **2.8+** 才引入的类，2.5.14 **没有** | `new SeekToCurrentErrorHandler(recoverer, backOff)` |
| `new ExponentialBackOffWithMaxRetries(3)` | 该类是 Spring Framework **5.3+** 才有的，你是 **5.2.15** | `ExponentialBackOff`（5.2 就有）+ `setMaxElapsedTime()` 控制总时长；重试次数由 handler 兜底 |
| `TopicBuilder.name(...)` | `TopicBuilder` 在 2.5.x 上是否存在需验证 | 保守用 `new NewTopic(name, partitions, replicas)`（自 0.11 起稳定存在） |
| `spring.json.trusted.packages` + `JsonSerializer` | 见第 2 节，**与第 4 周改包名冲突** | `StringSerializer` + Jackson 手动转 |

### 客户端 2.5.1 配 broker 3.6.1（KRaft）——兼容，但要写对 `advertised.listeners`

Kafka 协议向后兼容，2.5.1 的客户端连 3.6.1 的 broker 没问题。**唯一的坑在 `advertised.listeners`**：

- 客户端连上 bootstrap 后会拿到 broker 返回的 `advertised.listeners`，然后**改用那个地址重连**
- 若 broker 宣告的是虚拟机 IP，而客户端走的是 SSH 隧道（127.0.0.1:9092），客户端会绕过隧道直连虚拟机 IP → **隧道等于白建**
- **写法**：broker 侧设 `advertised.listeners=PLAINTEXT://localhost:9092`，配合隧道；或干脆走桥接 IP 直连（推荐，见 [env-setup.md](env-setup.md) 第 4 节）

---

## 1. 第 0 步（15 分钟）：API 冒烟验证，先于一切编码

**别急着写业务代码。** 先建一个空 `@SpringBootTest`，把下面 5 个 API 各写一行，跑一次 `mvn test-compile`：

```java
// ① Topic 声明（不依赖任何新类）
NewTopic t = new NewTopic("smoke-test", 6, (short) 1);

// ② 错误处理器（2.5.14 的正确写法）
DeadLetterPublishingRecoverer recoverer =
        new DeadLetterPublishingRecoverer(kafkaTemplate,
                (record, ex) -> new TopicPartition("smoke-dlq", 0));
ExponentialBackOff backOff = new ExponentialBackOff(1000L, 2.0);  // 1s → 2s → 4s
backOff.setMaxElapsedTime(15_000L);
SeekToCurrentErrorHandler handler = new SeekToCurrentErrorHandler(recoverer, backOff);
handler.addNotRetryableExceptions(org.springframework.dao.DuplicateKeyException.class);

// ③ 手动提交
//    @KafkaListener(topics = "...", concurrency = "3")
//    public void on(String payload, Acknowledgment ack) { ... }
```

**验收**：`mvn test-compile` 通过。

**任何一行编译不过，就当场停下改设计，不要带着不确定往下写**——这是本清单最重要的一条纪律。

> 若 `SeekToCurrentErrorHandler(recoverer, BackOff)` 这个构造器在 2.5.14 不存在，退回两步走：
> `new SeekToCurrentErrorHandler(recoverer, 3)` 然后用 `handler.setBackOff(backOff)`。
> 两种写法语义相同（都是"重试 N 次后交给 recoverer 投递死信"），编译期一试便知。

---

## 2. 序列化方案：选 String，不选 JsonSerializer（**这条与第 4 周联动**）

| | `JsonSerializer` / `JsonDeserializer` | **`StringSerializer` + Jackson 手动转（推荐）** |
|---|---|---|
| 配置成本 | 要配 `spring.json.trusted.packages` | 零配置 |
| 消息体积 | 带 `__TypeId__` 类型头，略大 | 纯净 JSON |
| **包名变更影响** | ⚠️ **类型头里含全限定类名，改包名 = 历史消息反序列化失败** | **无影响** |
| 排查难度 | 反序列化异常堆栈绕、类型头隐式 | 一眼看到原始字符串 |

**为什么这对你特别重要**：第 4 周的去痕任务要把 `com.hmdp` 改成你自己的包名。如果第 2 周用了 `JsonSerializer`，**改包名的那一刻，所有在途消息和死信表里的历史消息全部反序列化失败**——而且这个故障会在第 4 周才爆发，那时你已经很难联想到是第 2 周的技术选型导致的。

```yaml
spring:
  kafka:
    producer:
      key-serializer: org.apache.kafka.common.serialization.StringSerializer
      value-serializer: org.apache.kafka.common.serialization.StringSerializer
    consumer:
      key-deserializer: org.apache.kafka.common.serialization.StringDeserializer
      value-deserializer: org.apache.kafka.common.serialization.StringDeserializer
```

```java
// 生产
String payload = JSONUtil.toJsonStr(msg);
kafkaTemplate.send(KafkaTopics.ORDER_CREATED, String.valueOf(msg.getUserId()), payload);

// 消费
OrderCreatedMessage msg = JSONUtil.toBean(payload, OrderCreatedMessage.class);
```

---

## 3. 任务清单（按依赖排序，每天 2 小时）

### 阶段 A · 准备（10/10，半天）

- [ ] **A1 执行 DDL**：[sql/V2__l1_ddl.sql](sql/V2__l1_ddl.sql)（**先跑第 0 节的重复数据检查**，有重复先清理，否则唯一索引建不上）
- [ ] **A2 第 0 步 API 冒烟**（第 1 节），`mvn test-compile` 通过
- [ ] **A3 pom 加依赖**：`spring-kafka`（版本由 Boot 托管，**不要手写版本号**）、actuator、micrometer-prometheus
- [ ] **A4 `application.yaml`**：数据源抽成 `${SPRING_DATASOURCE_URL:...}` 环境变量（为 Docker 化预留）+ Kafka 配置（`acks: all`、`enable.idempotence: true`、`enable-auto-commit: false`、`ack-mode: manual_immediate`、`listener.concurrency: 3`）
- [ ] **A5 Topic 声明**：`NewTopic` Bean × 4（`order.created` 6 分区 / `order.retry` 3 / `order.cancel` 3 / `order.dlq` 1），key 统一用 `userId`
  > 为什么 key 用 `userId`：Kafka 只保证**分区内有序**，同 key 进同分区 → 同一用户的消费严格串行 → 从根上消除同用户并发下单竞态。这是"顺序性"的实务答案。

### 阶段 B · 生产端（10/11）

- [ ] **B1 `dto/mq/OrderCreatedMessage`**：只带 `orderId / userId / voucherId / createTime / traceId`
- [ ] **B2 `mq/OrderMessageProducer`**：`sendCreated / sendRetry / sendCancel`，统一 key=`userId`
- [ ] **B3 改 `seckillVoucher()`**：删队列与线程池（[:63-64](../src/main/java/com/hmdp/service/impl/VoucherOrderServiceImpl.java#L63-L64) 整段移除）、发事件、`return Result.ok(orderId)`
- [ ] **验收**：接口返回订单号；kafka-ui（或 `kafka-console-consumer`）能看到消息，key 是 userId

### 阶段 C · 消费端（10/12 – 10/13，★核心）

- [ ] **C1 `mq/OrderCreatedConsumer`**：幂等闸门 + 手动提交 + 失败分流（骨架见下）
- [ ] **C2 `doCreateOrder(msg)`**（独立 Bean，`@Transactional`）：
  - **`o.setId(msg.getOrderId())` ← BUG-4 的整改，漏了整条对账链就废了**
  - `seckillVoucherService.lambdaUpdate().setSql("stock = stock - 1").gt(stock, 0)` → 失败抛 `BizException`
  - `orderMapper.insert(o)` → 撞 `uk_user_voucher` 抛 `DuplicateKeyException`，**当正常业务分支处理**
- [ ] **C3 `KafkaErrorHandlerConfig`**：见第 0 节修正版
- [ ] **C4 `OrderDlqConsumer`**：落 `tb_mq_dead_letter` + 告警 + 人工重投接口
- [ ] **验收**：
  - 并发压同一用户 → **只落一单**
  - 故意让 `doCreateOrder` 抛异常 → 消息经重试后进 `order.dlq` 并落表
  - **重启应用 → 未消费消息不丢**（这是 A 组对照的关键差异）

```java
// C1 骨架：幂等闸门必须先于业务
@KafkaListener(topics = KafkaTopics.ORDER_CREATED, concurrency = "3")
public void onMessage(String payload, Acknowledgment ack) {
    OrderCreatedMessage msg = JSONUtil.toBean(payload, OrderCreatedMessage.class);
    try {
        try {
            consumeLogMapper.insert(new MqConsumeLog(String.valueOf(msg.getOrderId()),
                    KafkaTopics.ORDER_CREATED));
        } catch (DuplicateKeyException dup) {
            log.info("消息已消费过，跳过：orderId={}", msg.getOrderId());
            ack.acknowledge();
            return;                       // ① 幂等命中，正常返回
        }
        orderService.doCreateOrder(msg);  // ② 注入的 Bean，@Transactional 天然生效
        ack.acknowledge();                // ③ 成功才提交位点
    } catch (Exception e) {
        log.error("订单落库失败，转入重试：orderId={}", msg.getOrderId(), e);
        producer.sendRetry(msg);
        ack.acknowledge();
    }
}
```

> **注意**：这一段里 [VoucherOrderServiceImpl.java:71](../src/main/java/com/hmdp/service/impl/VoucherOrderServiceImpl.java#L71) 的 `AopContext.currentProxy()` **整个消失了**——消费者是 Spring Bean，直接注入 Service 调用即可。**"设计让问题不复存在"是这段改造最值得主动讲的一句话。**

### 阶段 D · 可靠性闭环（10/14 – 10/15）

- [ ] **D1 重试链**：`OrderRetryConsumer` + 退避（1s/2s/4s），超限转 `order.dlq`
- [ ] **D2 超时取消**：`OrderTimeoutTask` + `@EnableScheduling`

```java
@Scheduled(fixedDelay = 60_000)
public void cancelTimeoutOrders() {
    List<VoucherOrder> list = orderMapper.selectList(Wrappers.<VoucherOrder>lambdaQuery()
            .eq(VoucherOrder::getStatus, 1)        // ⚠️ 1 = 未支付（沿用表里已有语义，不是 0）
            .lt(VoucherOrder::getCreateTime, LocalDateTime.now().minusMinutes(15))
            .last("LIMIT 500"));
    list.forEach(o -> producer.sendCancel(new OrderCancelMessage(
            o.getId(), o.getUserId(), o.getVoucherId())));
}
```
  > **为什么扫表而不用延时消息**：① 不引额外组件；② **扫表可回溯**（随时能查"还有多少超时单没处理"），延时消息在 broker 里是黑盒；③ 代价是分钟级精度 + 轮询压力，靠 `idx_status_create` + `LIMIT` 分批缓解。**这三句就是完整答辩。**

- [ ] **D3 取消消费者**：置 `status = 4`（已取消）+ `cancel_time`，并**回滚 Redis 预占**（`HDEL` + 库存 `INCR`）
- [ ] **D4 `ReconcileTask` 对账 Job**（每 5 分钟）——**口径必须覆盖 v1 的三条静默丢单路径**（见 [v1-facts.md](v1-facts.md) BUG-3）：
  1. 读 `seckill:order:{voucherId}` Hash 全量 `userId → orderId`（预占台账）
  2. 按 orderId 分批（500）查 `tb_voucher_order`
  3. 差集 = Redis 有 / DB 无 → 补发消息 或 回滚 Redis
  4. **输出报表日志：预占数 / 落库数 / 差异数 / 修复数 ← 这就是简历上要写的数字**
- [ ] **D5 `seckill.lua` 加固**（四改）：
  - ① `orderKey` 改成 `seckill:order:{voucherId}`（**BUG-1**）
  - ② 先判存在再比较：`local stock = redis.call("GET", key); if (not stock) or (tonumber(stock) <= 0) then return 1 end`（**BUG-2**）
  - ③ `EXPIRE orderKey ttl`（v1 **从未设过 TTL**，用户会被永久锁死）
  - ④ **KEYS 真正传参**：现在 Java 端是 `Collections.emptyList()`，voucherId/userId 全走 ARGV —— 单机没事，**Redis Cluster 下会 CROSSSLOT 报错**。改成 `KEYS[1]=seckill:stock:{voucherId}`、`KEYS[2]=seckill:order:{voucherId}`，同 hash tag 保证同槽
- [ ] **D6 锁的收敛**：四份锁 → 两份（缓存重建用打磨后的轻量锁；订单链路用 Redisson）+ `docs/lock-design.md`

### 阶段 E · 验收（10/16）

- [ ] **E1 端到端**：并发 100 用户抢 10 库存 → **恰好 10 单**（不超卖、不重复）
- [ ] **E2 重启验证**：压测中重启应用 → **丢单数 = 0**（与 v1 的对比数字）
- [ ] **E3 对账验证**：手工造一条"Redis 有 / DB 无" → 5 分钟内被对账 Job 修掉
- [ ] **E4 写 `docs/l1-done.md`**：记录实际改了什么、哪些没做、为什么

---

## 4. 每日验收（当天没绿就不进入下一天）

| 日期 | 一句话验收 |
|---|---|
| 10/10 | `mvn test-compile` 通过，4 个 Topic 创建成功 |
| 10/11 | 秒杀接口能生产消息，key = userId |
| 10/12 | 消息能落库，订单 id = RedisIdWorker 生成的 id（**不再是自增**） |
| 10/13 | 同一用户并发下单只落一单；异常消息进 DLQ 且落表 |
| 10/14 | 重启应用不丢消息 |
| 10/15 | 超时 15 分钟的订单被自动取消，Redis 预占被回滚 |
| 10/16 | 对账报表有数字；并发 100 抢 10 = 恰好 10 单 |

---

## 5. 明确不做（止损线，与第 1 周一致）

- ❌ 不升 Spring Boot / JDK（路线 A 已定）
- ❌ 不装 Docker（无 WSL；Kafka 用虚拟机内的原生包或虚拟机内 Docker）
- ❌ 不加 Elasticsearch、不加分库分表
- ❌ 不改包名（**第 4 周的事**，本周改会让 docs 里所有行号引用失效）

---

## 6. 超期降级规则（★ 严格执行）

| 若卡在 | 降级动作 |
|---|---|
| 10/10 冒烟验证不过 | **停下**，只做"起 Kafka + 收发一条字符串消息"，不上业务 |
| 10/11 生产端不通 | 只换生产端，消费端暂时保留旧队列，博客写"我分两步迁移" |
| 10/13 幂等/重试/DLQ 没完 | **只保幂等**，重试与 DLQ 写成设计文档留 TODO，**不恋战** |
| 10/15 lua 加固没完 | 至少修 **BUG-1 + BUG-2**（各一行），TTL 与 KEYS 写进文档 |

> **记住：11 月投递需要的不是"功能全"，是"故事完整 + 有数字"。**
