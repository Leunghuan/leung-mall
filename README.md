# leung-mall · 本地生活服务后端

一个"能跑、能压、能讲"的本地生活服务后端：商户/点评/关注流之外，核心是一套**能扛秒杀、丢了能补**的下单链路。

不是教程项目的复刻：包名、库名、类名、DDL 全部自己重写过，v1（同步阻塞队列）与 v2（Kafka 事件）两版代码都在仓库历史里，四组对照压测的数据可复现。

---

## 1. 它解决什么问题

秒杀的本质矛盾：**库存只有 1 份，请求有 1 万份**。

- 让所有请求都去碰数据库 → 数据库先挂
- 只在 Redis 扣减、异步落库 → 一旦进程挂掉，Redis 扣了但订单没落，用户钱付了没货

这个项目选的是第三条路：**Redis 原子预占（拦住超卖）→ Kafka 事件（保证不丢）→ 消费者幂等落库（保证最终一致）→ 定时对账（兜住所有没想到的失败）**。

一句话概括设计取向：**能挡在 Redis 的绝不放到数据库，但数据库必须是最终可信的那一层。**

---

## 2. 架构

```
                     ┌──────────────┐
  浏览器 ──────────►  │  Nginx :80   │  静态页 + 图片（/imgs）
                     └──────┬───────┘
                            │ /api 反代
                     ┌──────▼───────────────────────────────┐
                     │  Spring Boot :8081                    │
                     │                                       │
   POST /voucher-order│ ① 时间窗校验（券信息走本地 Caffeine）  │
        /seckill/{id}│ ② RedisIdWorker 生成订单号             │
                     │ ③ seckill.lua：判库存+判重+扣减+记台账 │ ← 原子，唯一的并发闸门
                     │ ④ 发 order.created（key=userId）       │
                     │ ⑤ 立刻返回订单号                       │
                     └──────┬────────────────────────────────┘
                            │ Kafka（3 broker，order.created 6 分区）
                            ▼
                     ┌──────────────────────────────────────┐
                     │ 消费者（concurrency=3）                │
                     │ 锁 lock:order:<userId>（Redisson）     │
                     │ ① 幂等表 tb_mq_consume_log（uk_msg_id）│
                     │ ② DB 扣库存（stock > 0 乐观锁）        │
                     │ ③ 插订单（uk_user_voucher 唯一索引）   │
                     │ ④ 手动 ack                            │
                     └──────┬────────────────────────────────┘
                            │ 失败分流
                  ┌─────────┴──────────┐
                  ▼                    ▼
          order.retry（3 轮退避）   order.dlq（死信表 + 人工重投）
                  │
                  ▼
          ReconcileTask 每 5 分钟：Redis 台账 ↔ DB 订单，差异补发/回滚 + Prometheus 计数
```

四个 topic：`order.created`（下单）/ `order.retry`（重试）/ `order.cancel`（超时取消）/ `order.dlq`（死信）。

---

## 3. 技术选型：每个都写清"为什么不用另一个"

| 选了 | 为什么 | 为什么不用另一个 |
|---|---|---|
| **Spring Boot 2.3.12 + JDK 8** | 与目标岗位的主流技术栈对齐；JDK 8 仍是大量在跑的生产环境 | 升 Boot 2.7/JDK 17 只是"更现代"，本项目没有任何一处非升不可的特性——**升级的收益是简历好看，成本是全部依赖重调**，不值 |
| **Kafka**（不用 RabbitMQ） | 要的是**分区内有序 + 可重放**：同 `userId` 进同分区，天然串行；位点可回退，出事能重放 | RabbitMQ 的 ack/重投更简单，但**消息回放**和**按 key 顺序**要自己搭；本项目"重启不丢单"依赖的是位点，不是 ack |
| **Redis + Lua**（不用分布式锁做秒杀） | `seckill.lua` 里判库存/判重/扣减/记台账四步原子完成，**那一刻没有并发窗口**，加锁是多余的 | 分布式锁能防超卖，但把"原子性"从 Redis 单线程挪到了"抢锁-释放"的正确性上，多一个能错的环节 |
| **Redisson**（订单链路） | 需要**可重入 + 看门狗续期 + 拿不到能等**：事务持锁时间不可控 | 自研 `SET NX` 锁没有续期，事务一长锁就提前释放；只适合"重复执行幂等"的短临界区（缓存重建） |
| **Caffeine 2.8.8**（券信息） | 热点券每请求查一次 MySQL，实测占业务方法 **70.4%** 的耗时 | 3.x 是 Java 11 字节码，JDK8 下直接 `UnsupportedClassVersionError`；2.8.8 是 Boot 2.3 BOM 指定的版本 |
| **MySQL 唯一索引**（最后一道闸） | `uk_user_voucher` 保证"一人一单"这件事**不依赖任何应用层代码** | 只靠 Redis 判重：Redis 有 TTL、会被清、会主从延迟，不能当事实源 |
| **Micrometer + Prometheus** | 秒杀失败原因（库存不足/重复下单）必须能画图，否则只能 grep 日志 | 只打日志：线上出问题时，日志是事后取证，指标才是事前告警 |

---

## 4. 核心设计

### 4.1 秒杀链路：把并发挡在 Redis

- **库存预占**：`seckill.lua` 返回 `0/1/2` 三个码，分别代表成功/库存不足/重复下单。所有分支都在一次 Redis 往返里判定。
- **一人一单**：Lua 里查台账（`seckill:order:<voucherId>` 的 Hash，`userId → orderId`），DB 侧再用唯一索引兜底。**两层不是冗余**：Redis 挡掉 99% 的无效请求，DB 保证剩下 1% 也不会错。
- **订单号**：`RedisIdWorker` 用"时间戳 << 32 | Redis 自增"，全局唯一且趋势递增（对 B+ 树友好）。
- **响应即返回**：扣减成功就发事件并返回订单号，落库由消费者异步完成。代价是"Redis 扣了但消息没发出去"的窗口真实存在——交给对账。

### 4.2 可靠性：四条失败链路各有归属

| 失败点 | 谁兜 |
|---|---|
| 预占成功，发消息失败 | 对账：Redis 台账有、DB 无 → 补发 |
| 落库失败（DB 抖动） | `order.retry`，1s/2s/4s 三轮退避 |
| 重试耗尽 / 不可重试异常 | `order.dlq` + 死信表，人工重投 `POST /admin/mq/replay/{id}` |
| 位点未提交就崩 | Kafka 位点回退重投；幂等表 `uk_msg_id` 挡住重复落库 |

**为什么对账不问"是哪条路挂的"**：它只比对"Redis 台账"和"DB 订单"两个状态，差异就修。这样**以后新增失败路径不用改对账**——按不变量收敛，而不是按异常分支补偿。

### 4.3 缓存：三种问题，三套解法

| 问题 | 解法 | 在哪 |
|---|---|---|
| 穿透（查不存在的数据） | 空值缓存（30 分钟空串） | `ShopServiceImpl` |
| 击穿（热点 key 过期瞬间） | 互斥锁重建，**有界自旋**（5 次 + 指数退避 + 耗尽降级直查） | `ShopServiceImpl` |
| 雪崩（大批 key 同时过期） | TTL 加随机抖动 0~5 分钟 | `ShopServiceImpl` |
| 可用性优先（类型列表） | **逻辑过期**：值里带 `expireTime`，过期后返回旧值 + 后台异步重建，请求永不阻塞 | `ShopTypeServiceImpl` |

分界线是**数据能不能容忍旧值**：商户详情（价格/营业状态）用互斥锁要一致性；分类列表用逻辑过期要可用性。

### 4.4 可观测性

- **traceId**：`TraceIdFilter` 每请求生成 16 位 id，写 MDC 并回写 `X-Trace-Id` 响应头；MQ 消息体带 `traceId`，消费端接回 MDC —— **跨线程只能靠消息体，ThreadLocal 带不过去**。
- **业务指标**：`leung_seckill_total{result=...}`（success/sold_out/duplicate/not_found/...），`order_dlq_*`，对账修复/回滚计数。
- **为什么必须有业务指标**：秒杀的"库存不足"和"重复下单"都是 **HTTP 200**，HTTP 层的错误率永远是 0% —— 这正是四组压测踩过的坑。

---

## 5. 压测数据

**环境**：宿主 i7-13620H 10C/16T / 15.6GB / Win11；VMware NAT 虚拟机 2 vCPU / 6GB / Ubuntu；MySQL 8.4、Redis 7、Kafka 3.8（3 broker）。压测在宿主机原生环境跑，**不在 Docker 里**（WSL2 网络与 IO 开销会让数字偏低）。

**协议**（四组完全一致）：500 线程 / ramp-up 20s / 循环 20 → 10000 请求；1000 个**真实登录** token；每组跑 3 次取中位数；跑前清三张表 + DB/Redis 库存重置 + 清 Redis 台账。

| 指标 | A（v1 JVM 队列） | B（Kafka conc=1） | C（Kafka conc=3） | D（conc=3 + 批量 INSERT） |
|---|---|---|---|---|
| 下单 QPS | **502.6** | 501.4 | 493.9 | 501.2 |
| P50 / P99 (ms) | **7 / 20** | 17 / 244 | 32 / 126 | 15 / 152 |
| 落库订单（3 次） | 1000 / 1000 / 1000 | 同左 | 同左 | 同左 |
| 台账 − DB 差异 | **0** | 0 | 0 | 0 |
| 超卖 / 重复下单 | 0 / 0 | 0 / 0 | 0 / 0 | 0 / 0 |

结论（和预期相反的三条）：

1. **换 Kafka 没有提升吞吐。** 四组都停在约 500 QPS（差异 < 1.8%），因为 `seckill.lua` 是同步执行的，HTTP 必须等它返回 —— **瓶颈是同步 Redis 预占，不是 MQ**。
2. **Kafka 是用尾延迟换可靠性。** P99 从 A 的 20ms 涨到 126–244ms（生产端序列化 + send 进了请求路径），换来的是"重启不丢单"。
3. **消费者并发 1→3、批量 INSERT 都没改善尾部。** 每个用户只预占一单，`lock:order:<userId>` 上零竞争，多开线程只是多付开销。

**不超卖的独立验证**（库存置 10，100 个不同用户并发各请求一次）：DB 订单 **10 条、10 个不同 user_id**，DB 与 Redis 库存都归零，Redis 台账 10、幂等表 10、死信 0；
业务计数 `leung_seckill_total{result="success"}=10`、`{result="sold_out"}=90`。
注意后 90 次失败在 **HTTP 层全是 200** —— 所以这个指标不能看错误率，只能看业务计数。

**基于实测的优化**（券信息本地缓存 + 登录态读与续期合并成一次 Redis 往返 + 关掉 DEBUG SQL 日志）：

| 指标 | 优化前 | 优化后 |
|---|---|---|
| P50 / P99 | 25 / 189 ms | **8 / 49 ms** |
| 单线程吞吐 | 62 req/s | **94 req/s** |
| 8 线程吞吐 | 493 req/s | **771 req/s** |
| 500 线程压测 QPS | 505.7 | 504.4（**持平**） |

最后一行是这套实验最值钱的一条：**延迟降了 3 倍，QPS 却纹丝不动** —— 因为 500 线程的负载根本没把系统压饱和，10000 个请求里只有 1000 个真正成交。指标选错，再真实的优化也显示不出来。

---

## 6. 快速开始

### 6.1 中间件（Docker Compose）

```yaml
# docker-compose.yml
services:
  mysql:
    image: mysql:8.4
    command: ["--mysql-native-password=ON", "--character-set-server=utf8mb4"]
    environment:
      MYSQL_ROOT_PASSWORD: "123"
      MYSQL_DATABASE: leung
    ports: ["3306:3306"]
    volumes:
      - mysql-data:/var/lib/mysql
      - ./initdb:/docker-entrypoint-initdb.d:ro   # 放 schema + 初始化账号脚本
    healthcheck:
      test: ["CMD", "mysqladmin", "ping", "-h", "127.0.0.1", "-p123"]
      interval: 5s
      retries: 30

  redis:
    image: redis:7
    command: ["redis-server", "--appendonly", "yes", "--requirepass", "123456"]
    ports: ["6379:6379"]
    volumes: [redis-data:/data]

  kafka:
    image: apache/kafka:3.8.0
    ports: ["29092:29092"]
    environment:
      KAFKA_NODE_ID: 1
      KAFKA_PROCESS_ROLES: broker,controller
      KAFKA_LISTENERS: INTERNAL://0.0.0.0:9092,EXTERNAL://0.0.0.0:29092,CONTROLLER://0.0.0.0:9093
      KAFKA_ADVERTISED_LISTENERS: INTERNAL://localhost:9092,EXTERNAL://<宿主可访问的IP>:29092
      KAFKA_INTER_BROKER_LISTENER_NAME: INTERNAL
      KAFKA_LISTENER_SECURITY_PROTOCOL_MAP: INTERNAL:PLAINTEXT,EXTERNAL:PLAINTEXT,CONTROLLER:PLAINTEXT
      KAFKA_CONTROLLER_LISTENER_NAMES: CONTROLLER
      KAFKA_CONTROLLER_QUORUM_VOTERS: 1@localhost:9093
      KAFKA_OFFSETS_TOPIC_REPLICATION_FACTOR: 1
      KAFKA_TRANSACTION_STATE_LOG_REPLICATION_FACTOR: 1
      KAFKA_TRANSACTION_STATE_LOG_MIN_ISR: 1

volumes: { mysql-data: {}, redis-data: {} }
```

> **Kafka 为什么要双 listener**：`advertised.listeners` 不是 broker 自己的地址，而是"你以后来这个地址找我"。容器内客户端和宿主机客户端能到的地址不同，就必须各给一个。写错的症状是"连得上 bootstrap，但发消息一直超时"。

### 6.2 建库与账号

```sql
CREATE USER IF NOT EXISTS 'leung'@'%' IDENTIFIED WITH mysql_native_password BY '123';
GRANT ALL PRIVILEGES ON leung.* TO 'leung'@'%';
FLUSH PRIVILEGES;
```

> `mysql_native_password` 是给 `mysql-connector-java 5.1.47` 用的。升到 `mysql-connector-j 8.x` 后即可删掉，见 Roadmap。

### 6.3 启动

```bash
mvn clean package -DskipTests
java -jar target/leung-mall-0.0.1-SNAPSHOT.jar
```

配置全部支持环境变量覆盖：

```bash
SPRING_DATASOURCE_URL=jdbc:mysql://127.0.0.1:3306/leung?useSSL=false&allowPublicKeyRetrieval=true
SPRING_DATASOURCE_USERNAME=leung
SPRING_DATASOURCE_PASSWORD=123
SPRING_REDIS_HOST=127.0.0.1
SPRING_REDIS_PASSWORD=123456
SPRING_KAFKA_BOOTSTRAP_SERVERS=127.0.0.1:29092
```

启动后：

- 健康检查 `GET /actuator/health`
- 指标 `GET /actuator/metrics`、`GET /actuator/prometheus`

### 6.4 冒烟

```bash
# 1. 发验证码（开发环境把验证码写进 Redis，日志里能看到）
curl -X POST 'localhost:8081/user/code?phone=13800000001'

# 2. 登录拿 token
curl -X POST localhost:8081/user/login -H 'Content-Type: application/json' \
     -d '{"phone":"13800000001","code":"123456"}'

# 3. 秒杀
curl -X POST localhost:8081/voucher-order/seckill/1 -H 'authorization: <token>'
```

---

## 7. 踩坑与取舍（真跑出来的，不是编的）

### 7.1 两个真 Bug

**刚下单的订单被当超时单取消。** JDBC 连接串写着 `serverTimezone=UTC`，MySQL 也跑在 UTC，而定时任务用 `LocalDateTime.now()`（宿主 +08:00）减 15 分钟去比 `create_time` —— 差 8 小时，于是**每条新订单创建后几秒内就被判超时**。压测时表现为"1000 单里有 118 单被取消、库存被还回去"。

修法不是调参数，而是**去掉跨时区比较**：超时线交给 DB 算（`create_time < NOW() - INTERVAL 15 MINUTE`），左右同源；连接串上那个强制时区也一并去掉。

**对账读到错误类型的 key 就整轮中断。** v1 把台账写成 `seckill:order:<userId>` 的 Set，v2 期望 `seckill:order:<voucherId>` 是 Hash，而券 id 和用户 id 都是小整数，命名空间撞上是常态。原来一次 `HSCAN` 抛 `WRONGTYPE`，整轮对账就废了。

修法是两层：读之前先 `TYPE` 验类型（不是 hash 就跳过）；每张券的失败用 try/catch 隔离，汇总行里记"失败 N 张"。

### 7.2 缓存重建：从递归改到有界自旋

原来抢不到锁就 `Thread.sleep(50); return queryById(id);` —— 没有上限，锁一直被占就无限加深调用栈。改成 5 次自旋 + 20/40/80/160/200ms 退避 + 耗尽后降级直查数据库。实测 20 并发、锁竞争场景下：只回源 1 次，且没有一个请求被无限阻塞。

### 7.3 说清楚"没做到什么"

- **Kafka 没提升 QPS**：这条写进 README 而不是藏起来，因为它是四组实验的结论，也是"指标选错就看不出优化"的证据。
- **D 组（批量 INSERT）是负结果**：改了没提升，根因是响应在 Kafka 生产端就返回了，DB 写入不在响应路径上。保留这个分支是为了"排除性证据"，不是成果。
- **对照组有缺陷**：A 组是 v1 代码，B/C/D 是 v2，日志级别相同但 v2 多一套消费者线程在打 SQL，A 的延迟优势里混入了这部分。

---

## 8. 目录

```
src/main/java/com/leung/
├── config/        # 异常处理、TraceId 过滤器、Kafka、缓存线程池、指标
├── controller/    # 11 个 REST 控制器
├── dto/           # Result / 登录表单 / MQ 消息体
├── entity/        # MyBatis-Plus 实体
├── mapper/        # Mapper 接口
├── mq/            # 生产端、消费端、死信、消息统一入口
├── service/       # 业务接口与实现（秒杀在 VoucherOrderServiceImpl）
├── task/          # 超时取消、对账
└── utils/         # 锁、ID 生成、登录拦截、参数断言、TraceId
src/main/resources/
├── seckill.lua    # 预占脚本（判库存+判重+扣减+记台账）
├── login_touch.lua# 登录态读 + 续期合并成一次往返
├── mapper/        # XML
└── db/            # 增量 DDL（幂等）
```

---

## 9. Roadmap（没做的，诚实写）

| 项 | 现状 | 打算 |
|---|---|---|
| `@CacheGavin` 缓存注解 | 未做 | 把"穿透/击穿/雪崩/逻辑过期"收成注解参数，`ShopServiceImpl` 能从 160 行压到 60 行 |
| 参数校验 | 手写 `Params` 断言 | 补 `spring-boot-starter-validation` 后换成 `@Valid`（离线仓库缺 hibernate-validator，见 `Params` 注释） |
| 接口文档 | 未接 | Knife4j 3.0.2（依赖已在本地仓库） |
| 驱动升级 | `mysql-connector-java 5.1.47` | 升 `mysql-connector-j 8.x`，彻底摆脱 `mysql_native_password` |
| 多实例验证 | 单实例 | 定时任务的 Redisson 互斥只在单实例上验过；多实例下"只有一个实例在扫单"没实测 |
| Kafka 数据卷 | 未挂 | 重建容器会丢 topic 与位点，压测重跑前必须补 |
| 容器化交付 | 中间件已容器化 | app 进 compose（`bootstrap-servers` 改服务名 `kafka:9092`）+ GitHub Actions 出绿标 |
| 锁 key 命名 | `lock:lock:shop:1`（双前缀） | 功能正确但误导，属独立清理项 |

---

## 10. 相关文档

`notes/` 目录（**不进仓库**，AI 生成的笔记统一放本地）里有更细的过程记录：压测原始数据、Arthas 实测耗时占比、对账面试底稿、D 组负结果报告、环境搭建与踩坑。
