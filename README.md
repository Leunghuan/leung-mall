# leung-mall

基于 Java 8、Spring Boot 2.3 和 MyBatis-Plus 的本地生活服务后端，支持商铺、点评、关注、秒杀及订单交易。

核心流程：**异步建单 → 模拟支付 → 商家核销，或超时取消 / 未核销全额退款**。当前已完成阶段一至四，支付与退款均为本地模拟。

## 主要功能

| 模块 | 实现 |
|---|---|
| 用户与权限 | 验证码登录、Sa-Token + Redis 会话、RBAC、商家店铺归属校验 |
| 商铺与内容 | 商铺 / 分类、GEO 附近查询、点评 / 点赞、关注流、图片上传校验 |
| 缓存 | Redis 空值缓存、互斥重建、TTL 抖动、分类逻辑过期、Caffeine 券信息缓存 |
| 可靠建单 | Lua 原子预占与写 Stream、可靠转投 Kafka、消费幂等、重试 / 死信、对账补发与终止补偿 |
| 到期取消 | MySQL Outbox、RocketMQ 定时检查、统一关单、五分钟分页扫描兜底 |
| 交易闭环 | 订单成交快照、模拟支付、商家核销、全额模拟退款、任务租约恢复、业务审计 |
| 库存与观测 | MySQL / Redis 幂等返库存、TraceId、Micrometer / Prometheus 指标 |

技术栈：**MySQL 8.4 · Redis 7 · Kafka 3.8 · RocketMQ 5.x · Redisson · Caffeine · Sa-Token · Knife4j**。

## 核心链路

```mermaid
flowchart LR
    A[秒杀请求] --> B[Redis Lua：预占 / 台账 / Stream]
    B --> C[可靠转投 Kafka]
    C --> D[MySQL事务：幂等 / 库存 / 订单 / Outbox]
    D -->|Outbox投递| E[RocketMQ到期检查]
    E --> F[统一关单服务]
    G[五分钟分页扫描] --> F
    F --> H[MySQL返库存 + Redis归还待办]
    H --> I[Lua按订单幂等归还]
```

- **建单可靠性**：Kafka 确认后才确认 Stream 消息；未确认消息可认领重投，对账继续补发与兜底。恢复能力依赖 Redis / MySQL / 消息服务的持久化。
- **并发裁决**：支付与关单共用订单行锁及数据库时间；核销与退款均从“已支付”状态竞争迁移。
- **退款恢复**：固定退款号、处理租约、退避重试；结果未知进入 `REVIEW`，不直接判失败或释放退款占位。
- **库存一致性**：取消 / 退款与 MySQL 返库存、Redis 归还待办同事务；Lua 按订单防重，保留购买台账，售卖活动结束后不重开库存。

订单状态：`1 未支付 → 2 已支付 → 3 已核销`；`1 → 4 已取消`；`2 → 5 退款中 → 6 已退款`。退款明确失败时允许 `5 → 2`。

## 运行

### 新建开发环境

需要 JDK 8、Maven、Docker Compose。复制配置并填写密码后运行：

```bash
cp .env.example .env
mvn clean verify
docker compose --profile full up -d --build
```

仓库 Compose 提供 **MySQL、Redis、单节点 Kafka 和应用**，新 MySQL 数据卷首次启动自动执行 `initdb/`。不包含 RocketMQ；默认仍可通过扫描取消超时订单。已有三节点 Kafka 环境只升级应用，不用该单节点配置覆盖集群。

### 连接已有中间件

先设置下列环境变量，再运行 JAR。已有数据库按顺序补执行 `initdb/` 中尚未应用的 `06-*.sql` 至 `11-*.sql`，不重跑基础数据初始化。

| 环境变量 | 配置 |
|---|---|
| `SPRING_PROFILES_ACTIVE` | 单节点 `dev`；三节点 `dev,cluster` |
| `SPRING_DATASOURCE_URL` | MySQL JDBC 地址，数据库名 `leung` |
| `SPRING_DATASOURCE_USERNAME` / `SPRING_DATASOURCE_PASSWORD` | 数据库账号 / 密码 |
| `SPRING_REDIS_HOST` / `SPRING_REDIS_PASSWORD` | Redis 地址 / 密码，端口默认 6379 |
| `SPRING_KAFKA_BOOTSTRAP_SERVERS` | 可达的 Kafka 地址列表，逗号分隔 |

```bash
mvn clean verify
java -Duser.timezone=Asia/Shanghai -jar target/leung-mall-0.0.1-SNAPSHOT.jar
```

首次管理员可通过 `LEUNG_BOOTSTRAP_ADMIN_PHONE` 配置本人手机号，初始化后清空。商家操作须先授予角色并绑定店铺；秒杀前需创建金额和核销有效期完整的券。

### 可选开关

| 环境变量 | 作用 |
|---|---|
| `LEUNG_PAYMENT_MOCK_ENABLED=true` | 启用模拟支付 / 退款，仅允许 `dev` 或 `demo` 环境；默认关闭 |
| `LEUNG_REFUND_ENABLED=false` | 暂停退款处理，申请保留；模拟启用后默认运行 |
| `LEUNG_OUTBOX_ENABLED=true` | 启用到期事件投递，默认关闭 |
| `LEUNG_TIMEOUT_CONSUMER_ENABLED=true` | 启用 RocketMQ 到期消费，默认关闭 |
| `LEUNG_ROCKETMQ_ENDPOINTS` | RocketMQ Proxy gRPC 地址，例如 `<host>:8088` |

启用 RocketMQ 前，准备 NameServer、Broker、Proxy，并创建 `DELAY` 类型主题 `order-timeout-check` 和消费组 `order-timeout-check-group`。

IDEA 运行需直接配置环境变量，不会自动读取 `.env`；使用 Compose 时，新增应用变量需传入 `app.environment` 或 `env_file`。

默认地址：接口文档 `http://localhost:8081/doc.html`（dev），健康检查 `http://localhost:8081/actuator/health`。其余监控接口需管理员权限。

## 主要接口

登录后统一使用请求头 `authorization: <token>`。

| 接口 | 说明 / 权限 |
|---|---|
| `POST /user/code?phone=...` | 发送验证码；dev 控制台输出，短信为开发桩 |
| `POST /user/login` | 验证码登录，返回 token |
| `POST /voucher-order/seckill/{id}` | 登录用户秒杀，返回受理订单号 |
| `GET /voucher-order/{id}` | 本人查询处理结果、订单状态及成交快照 |
| `POST /payments/mock` | 本人模拟支付，金额取订单快照 |
| `POST /merchant/orders/{id}/redeem` | 绑定店铺商家核销；管理员可按权限操作 |
| `POST /voucher-order/{id}/refund` | 本人申请未核销订单全额退款 |
| `GET /voucher-order/{id}/refund` | 本人查询退款结果 |
| `POST /admin/refunds/{refundNo}/retry` | 管理员同号恢复待核查的模拟退款 |

支付 / 退款请求使用 `requestKey` 防重，同次请求重试沿用原键。秒杀返回订单号仅表示已受理；退款申请成功也不表示已经退款，最终结果通过查询接口确认。

## 验证与后续

阶段四验收（2026-11-13）：**218 项测试，215 通过，3 项旧外部测试跳过**。已验证支付 / 关单与核销 / 退款竞态、重复请求、租约恢复、事务回滚及 Redis 归还确认失败后的恢复。

最终 JAR 已通过隔离 MySQL / Redis 下的支付、核销、退款与后台库存归还 HTTP 验收；该次订单由夹具准备，未重新跑完整 Lua → Stream → Kafka 建单链。普通 `mvn clean verify` 不自动启用真实中间件用例。历史压测不代表当前版本吞吐上限。

测试见 `src/test/java/com/leung/auth/` 和 `src/test/java/com/leung/order/`；增量脚本见 `initdb/`，运行配置见 `src/main/resources/application*.yaml`。

后续阶段：缓存失效补偿、GEO 同步、滑动窗口限流、商家订单查询与异步导出、故障演练及性能复测。
