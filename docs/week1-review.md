# 第 1 周验收报告（D7 · 10/9 填写）

> 用法：**边做边填**，不要等到 10/9 补。带 `（待填）` 的地方填完就把标记删掉。
> 这份报告是第 3 周压测"环境可复现"的唯一依据，也是面试被问"你环境是什么"时的答案来源。

---

## 1. 三条硬验收

### A. v1 已冻结

```powershell
cd C:\Users\HuiSi\Desktop\HeiMaDIanPing\hm-dianping
git add -A
git commit -m "chore: freeze v1 baseline + week1 docs"
git tag -a v1-baseline -m "v1: Lua + JVM queue (A组压测对照版本)"
git tag    # 把输出粘在下面
```

```
（粘贴 git tag 的输出）
```

- [ ] `v1-baseline` 出现在列表里
- [ ] `git status` 干净（docs/ 已提交）

### B. 环境复活

```powershell
powershell -ExecutionPolicy Bypass -File docs\scripts\check-env.ps1 -Full
```

```
（粘贴完整输出）
```

- [ ] 4 项全 PASS
- [ ] 应用能启动，登录接口能返回 token（截图或请求响应粘在这里）

### C. 归档完成

- [ ] [v1-facts.md](v1-facts.md)：4 个 Bug + 事实清单
- [ ] [v1-jvm-queue.md](v1-jvm-queue.md)：注释代码归档
- [ ] [env-setup.md](env-setup.md)：环境与压测修正
- [ ] [reading-guide.md](reading-guide.md)：D3–D5 任务卡
- [ ] [l1-checklist.md](l1-checklist.md)：第 2 周施工清单
- [ ] [lua-tests/seckill_v1_spec.lua](lua-tests/seckill_v1_spec.lua)：实跑复现 2 个 Bug
- [ ] 精读产出：`seckill-v1-flow.md` / `lock-inventory.md` / `v1-assets.md`（D3–D5 填）

---

## 2. 悬而未决的结论：BUG-4 到底多严重

D2 连上数据库后执行，把结果原样贴进来：

```sql
SHOW CREATE TABLE tb_voucher_order;
```

```
（粘贴输出，重点看 id 有没有 AUTO_INCREMENT）
```

```sql
SELECT COUNT(*) FROM tb_voucher_order;
SELECT * FROM tb_voucher_order LIMIT 5;
```

```
（粘贴输出）
```

**结论（三选一，打勾并说明理由）**：

- [ ] `id` **没有** AUTO_INCREMENT，且订单表为空 → 严格模式下订单**根本插不进去**，秒杀落库从始至终是坏的
- [ ] `id` **没有** AUTO_INCREMENT，但表里有数据 → 说明 sql_mode 非严格或表被手工改过，需要进一步确认
- [ ] `id` **有** AUTO_INCREMENT → 那就是"订单号不一致"（返回雪花 ID，库里自增 ID），严重度降一档但仍必须修

把结论同步回 [v1-facts.md](v1-facts.md) 的 BUG-4 小节。

---

## 3. 环境版本快照（第 3 周压测必填）

| 项 | 值 |
|---|---|
| 宿主机 CPU / 内存 | （待填，`wmic cpu get name` / 任务管理器） |
| 宿主机系统 | （待填） |
| 虚拟机平台 | （待填：VMware / VirtualBox） |
| 虚拟机分配 vCPU / 内存 | （待填） |
| 虚拟机 Ubuntu 版本 | （待填：`lsb_release -a`） |
| MySQL 版本 | （待填：`select version();`） |
| Redis 版本 | （待填：`redis-cli info server \| grep version`） |
| Kafka 版本 | 3.6.1（第 2 周装） |
| 访问方式 | SSH 端口转发 3307 / 6380（**压测前需改桥接直连**，见 [env-setup.md](env-setup.md) 第 4 节） |
| JDK / Maven | 1.8.0_202 / 3.9.x |
| Spring Boot | 2.3.12.RELEASE |
| spring-kafka / kafka-clients | 2.5.14.RELEASE / 2.5.1 |

---

## 4. 精读成果（D3–D5）

| 产出 | 完成 | 自评：能不能不看代码讲 3 分钟 |
|---|---|---|
| `seckill-v1-flow.md`（秒杀时序图 + 失败模式） | [ ] | （待填） |
| `lock-inventory.md`（四份锁对比 + 收敛方案） | [ ] | （待填） |
| `v1-assets.md`（资产清单 + 追问预案） | [ ] | （待填） |

**核心自测题**（合上代码，口头回答，答不出就回读）：

1. 秒杀请求从 Controller 到 DB 经过几个环节？每个环节失败会怎样？
2. 4 个 Bug 各自的**触发条件**是什么？（不是结论，是条件）
3. 项目里有几套锁？为什么会有四份？
4. BUG-4 为什么演示时发现不了？你是怎么发现的？

---

## 5. LeetCode 打卡（本周 ≥ 7 题）

| 日期 | 题目 | 类型 | 是否独立做出 |
|---|---|---|---|
| 10/3 | | | |
| 10/4 | | | |
| 10/5 | | | |
| 10/6 | | | |
| 10/7 | | | |
| 10/8 | | | |
| 10/9 | | | |

---

## 6. 本周复盘

### 计划 vs 实际

| 原计划 | 实际 | 偏差原因 |
|---|---|---|
| D1 环境清点 + 冻结 v1 | | |
| D2 环境复活 | | |
| D3–D5 精读 | | |
| D6 注释归档 | | |
| D7 验收 | | |

### 卡住的地方（写具体现象，不要写"有点难"）

（待填）

### 下周（L1 改造）要调整的

（待填）

---

## 7. 本周最大的三个收获（写给自己，面试时直接能用）

1. （待填）
2. （待填）
3. （待填）
