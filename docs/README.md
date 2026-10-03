# docs 索引

> 第 1 周（2026-10-03 – 10-09）产出 ｜ **v1 冻结于 tag `v1-baseline`，本周不修改任何业务代码**
>
> 原因：v1 是第 3 周 A/B/C/D 四组压测中 **A 组的对照组**。改动它就等于毁掉"改造前"的基准。

| 文档 | 用途 | 状态 |
|---|---|---|
| [v1-facts.md](v1-facts.md) | **v1 全部代码事实 + 4 个真 Bug**（带行号、实跑证据、整改清单） | ✅ D1 |
| [v1-jvm-queue.md](v1-jvm-queue.md) | 早期同步版实现归档 + 演进三阶段 + 博客 1 提纲 | ✅ D6（提前） |
| [env-setup.md](env-setup.md) | 环境搭建、验收清单、**压测环境修正**（SSH 隧道问题） | ✅ D2 |
| [lua-tests/seckill_v1_spec.lua](lua-tests/seckill_v1_spec.lua) | 可运行的缺陷复现测试，**不需要启动 Redis** | ✅ D1 |
| [reading-guide.md](reading-guide.md) | D3–D5 精读任务卡（读什么 + 带着什么问题 + 必须能回答什么） | ✅ |
| [l1-checklist.md](l1-checklist.md) | **第 2 周 Kafka 改造施工清单**（已按 Boot 2.3.12 的真实依赖版本修正） | ✅ D7（提前） |
| [scripts/tunnel.cmd](scripts/tunnel.cmd) | 双击建 SSH 隧道（3307 / 6380），改一行 VM 地址即可 | ✅ |
| [scripts/check-env.ps1](scripts/check-env.ps1) | D2 四条验收一键跑完（`-Full` 会执行 `mvn package`） | ✅ |
| [scripts/settings.xml](scripts/settings.xml) | Maven 配置模板：localRepository 指向 `C:\My_App\LocalMaven` | ✅ |
| [sql/V2__l1_ddl.sql](sql/V2__l1_ddl.sql) | 第 2 周 DDL（已按 v1 真实表结构修正，含前置检查与回滚脚本） | ✅ |
| `seckill-v1-flow.md` | 秒杀链路时序图与各环节失败模式 | D3 |
| `lock-inventory.md` | 项目里四份锁实现的对比与收敛方案 | D4 |
| `v1-assets.md` | 可讲资产清单 + 追问预案 | D5 |
| `week1-review.md` | 第 1 周验收报告 + 环境版本快照 | D7 |

---

## 复现 v1 的缺陷（一条命令，无需 Redis / MySQL）

```powershell
& 'C:\My_App\LuaForWindows\5.1\lua.exe' `
  'docs\lua-tests\seckill_v1_spec.lua' `
  'src\main\resources\seckill.lua'
```

期望输出：`7 checks, 1 failed`

- **Case 1** 打印 BUG-2 的崩溃与行号：`seckill:10: attempt to compare nil with number`
- **Case 2** 打印 BUG-1 的误判：第二次买**另一张券**却返回 `2`（请勿重复下单）
- **Case 3** 是对照组：把 `orderKey` 改成按 `voucherId` 后 7 项断言全过，证明修复方向正确且真正的重复下单仍被拦截
