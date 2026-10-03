# 环境搭建与验收（让 v1 跑起来）

> 冻结日 2026-10-03 ｜ 对应第 1 周 D2 ｜ 目标：`mvn clean package` 通过 + 应用能起来 + 登录接口通

---

## 0. 环境真相（先纠正认知，与改造方案原文不同）

v1 的 MySQL 与 Redis **不在 Windows 宿主机上**，而是跑在 **Ubuntu 虚拟机**里，宿主机通过 **SSH 端口转发**访问：

```
宿主机 127.0.0.1:3307  ──SSH隧道──►  虚拟机 127.0.0.1:3306   (MySQL)
宿主机 127.0.0.1:6380  ──SSH隧道──►  虚拟机 127.0.0.1:6379   (Redis)
```

这解释了三件之前看起来矛盾的事：

| 现象 | 原因 |
|---|---|
| 宿主机找不到 `mysqld.exe` / `redis-server.exe` | 服务端根本不在宿主机 |
| 注册表无 MySQL/Redis 卸载记录、无 Windows 服务 | 同上 |
| [application.yaml:8,13](../src/main/resources/application.yaml#L8) 用的是 3307 / 6380 而非默认端口 | **这不是笔误，是隧道端口**，不要"顺手改成 3306/6379" |

### 由此推出的三条铁律（第 2、3 周必须记住）

1. **开发前先开虚拟机、再建隧道**，否则应用启动时直接连不上数据库。
2. **隧道断开的表现是"连接超时 / Communications link failure"，不是"密码错误"**。看到连接类异常先查隧道，别去改密码。
3. **压测绝不能走 SSH 隧道**（原因见第 4 节，这条会直接影响第 3 周的数据可信度）。

---

## 1. 建立隧道（每次开机第一条命令）

> 把 `<user>` 和 `<vm-ip>` 换成你的虚拟机登录信息。虚拟机 IP 可在虚拟机内用 `ip addr` 查到。

```powershell
ssh -N -o ServerAliveInterval=30 -o ServerAliveCountMax=3 `
    -L 3307:127.0.0.1:3306 `
    -L 6380:127.0.0.1:6379 `
    <user>@<vm-ip>
```

参数含义（面试若问到"你的隧道怎么保活"能答）：

- `-N`：只做端口转发，不打开远程 shell
- `ServerAliveInterval=30` + `ServerAliveCountMax=3`：每 30 秒发心跳，连续 3 次无响应（90 秒）后 SSH 主动退出。**不加这两个参数，网络切换后隧道会"假死"——端口还在监听，但数据发不出去**，这是最难排查的一种故障。

**保持这个窗口不要关**。关掉窗口 = 断开隧道。

### 验证隧道是否通

```powershell
Test-NetConnection 127.0.0.1 -Port 3307 -InformationLevel Quiet
Test-NetConnection 127.0.0.1 -Port 6380 -InformationLevel Quiet
```

两个都要返回 `True`。

> 更强的一步验证：用客户端真连一次。宿主机已装 **Another Redis Desktop Manager 1.5.5**（连 `127.0.0.1:6380`）和 Navicat / DataGrip（连 `127.0.0.1:3307`，用户 `root` / 密码 `123`，库 `hmdp`）。宿主机没有 mysql 命令行客户端，用图形客户端，或进虚拟机内执行 `mysql -uroot -p`。

---

## 2. 修 JAVA_HOME（当前配置是错的，必须先改）

实测现状：

| 项 | 当前值 | 判断 |
|---|---|---|
| PATH 里的 `java` | `1.8.0_202`（Oracle javapath） | ✅ 正确 |
| `JAVA_HOME` | `C:\My_App\JDK21` | ❌ **错误** |
| `javac` | 21.0.12（来自 JDK21） | ❌ 会被 Maven 采用 |

**为什么这是必须先修的坑**：Maven 编译时用的是 `JAVA_HOME`，不是 PATH。用 JDK21 去编译 Spring Boot 2.3.12 + 老版 Lombok，报错信息会非常迷惑（注解处理器崩溃、`ExceptionInInitializerError` 之类），很容易让人以为是依赖坏了，白白耗掉一整晚。

```powershell
# 1) 改 JAVA_HOME（setx 写入用户环境变量，永久生效）
setx JAVA_HOME "C:\My_App\JDK8"

# 2) 关掉当前终端，重新打开一个（setx 不影响已开终端）

# 3) 验证
echo $env:JAVA_HOME                          # 期望 C:\My_App\JDK8
& "$env:JAVA_HOME\bin\java.exe" -version     # 期望 1.8.0_202
```

> 注：JDK21 保留不动。第 2 个 AI 项目（Spring AI 需要 Boot 3）会用到它，两个项目用不同 JDK 是正常做法——**前提是用 `JAVA_HOME` 切换，而不是靠 PATH 顺序碰运气**。

---

## 3. 安装独立 Maven 并统一本地仓库

### 现状

- `mvn` 命令**不存在**。唯一可用的 Maven 在 IDEA 内置目录：
  `C:\My_App\Intellji_IDEA\IntelliJ IDEA 2026.2\plugins\maven-plugin\lib\maven3\bin\mvn.cmd`
- 机器上有**两个**本地仓库：

| 仓库路径 | 是否有 redisson | 判断 |
|---|---|---|
| `C:\My_App\LocalMaven` | ✅ 有 | **项目实际在用这个** |
| `C:\Users\HuiSi\.m2\repository` | ❌ 没有 | 另一个，弃用 |

**必须把 localRepository 指到 `C:\My_App\LocalMaven`**，否则 Maven 会去另一个仓库、发现缺依赖然后全部重新下载。

### 步骤

1. 解压 `apache-maven-3.9.9-bin.zip` 到 `C:\My_App\Maven`（最终路径形如 `C:\My_App\Maven\apache-maven-3.9.9\bin\mvn.cmd`）
2. PATH 追加 `C:\My_App\Maven\apache-maven-3.9.9\bin`
3. 在 `C:\My_App\Maven\apache-maven-3.9.9\conf\settings.xml` 里配置（或放到 `~/.m2/settings.xml`）：

```xml
<settings>
  <localRepository>C:\My_App\LocalMaven</localRepository>
  <mirrors>
    <mirror>
      <id>aliyun</id>
      <mirrorOf>central</mirrorOf>
      <url>https://maven.aliyun.com/repository/public</url>
    </mirror>
  </mirrors>
</settings>
```

### 验收

```powershell
mvn -v
# 期望看到三行：
#   Apache Maven 3.9.x
#   Maven home: C:\My_App\Maven\...
#   Java version: 1.8.0_202, vendor: Oracle Corporation   ← 这一行最关键
```

---

## 4. ⚠️ 压测环境的重要修正（第 3 周前必须解决）

改造方案第 9 节原本写的是"压测在本机原生环境做"。**现在这个前提不成立了**：DB 和 Redis 在虚拟机里，宿主机只能通过 SSH 隧道访问。

**为什么不能用 SSH 隧道压测**：

| 问题 | 后果 |
|---|---|
| SSH 是单连接加密通道，所有 MySQL 流量挤在一条 TCP 上 | 吞吐受限于 SSH 加解密，QPS 会被压到远低于真实值 |
| 隧道引入额外的一次内存拷贝 + 加解密 | 延迟抖动大，**P99 数字不可信**，而这正是简历上要写的那一列 |
| 长压测中途隧道可能被掐断 | 压到一半全失败，数据整批作废 |

**推荐做法（按优先级）**：

1. **虚拟机桥接模式 + 直连 IP**（首选）
   - 虚拟机网卡改桥接，用 `ip addr` 拿到 IP（如 `192.168.x.x`）
   - 把 `application.yaml` 里的 host 从 `127.0.0.1` 改成虚拟机 IP（用 env 变量注入，方便切换——这个改造本来就在计划里）
   - MySQL 侧需要：`bind-address = 0.0.0.0`（`/etc/mysql/mysql.conf.d/mysqld.cnf`）+ 授权远程用户 `GRANT ALL ON hmdp.* TO 'root'@'%'`
   - Redis 侧需要：`bind 0.0.0.0` + `protected-mode no`（**仅限本机内网，别暴露公网**）
   - 好处：没有 SSH 加解密开销，数字更接近真实
2. **VMware NAT 端口转发**（次选）
   - 在 VMware 虚拟网络编辑器里把宿主端口直接映射到虚拟机端口，效果等价于"不带加密的隧道"
3. **退路**：若两者都做不了，就**如实记录**"压测链路为 SSH 隧道转发"，并额外测一组"隧道 vs 直连"的对照。**能在简历/面试里主动说出这个限制，比藏起来强得多。**

> 无论走哪条路，压测报告中必须记录：宿主机规格（CPU/内存/系统）、虚拟机规格（分配的 vCPU/内存）、虚拟化平台（VMware/VirtualBox）、DB 与 Redis 的部署位置。**"数字可复现"的前提是"环境可描述"。**

---

## 5. D2 验收清单（4 条全绿才算完成）

- [ ] `mvn -v` → `Java version: 1.8.0_202`，`Maven home` 指向独立安装的 Maven
- [ ] 隧道通：3307 与 6380 两个端口 `Test-NetConnection` 均为 `True`（可直接跑 `docs\scripts\check-env.ps1` 一键验前 3 条），图形客户端能连上并看到 `hmdp` 库的 11 张表
- [ ] **连上库后立刻执行这两条**（决定 [v1-facts.md](v1-facts.md) 里 BUG-4 的最终结论）：
      `SHOW CREATE TABLE tb_voucher_order;` → 看 `id` 有没有 `AUTO_INCREMENT`
      `SELECT COUNT(*) FROM tb_voucher_order;` → 有没有成功落库过的秒杀订单
- [ ] `mvn clean package -DskipTests` → **BUILD SUCCESS**
- [ ] 应用启动无异常，登录接口能返回 token（前端或 Postman 任一方式）

### 卡住时的降级顺序

1. 独立 Maven 装不好 → 先用 IDEA 内置 Maven 把项目跑起来，独立 Maven 隔天补
2. 隧道连不上 → 进虚拟机确认 MySQL/Redis 进程在跑（`systemctl status mysql` / `redis-cli ping`）
3. `mvn` 下载依赖卡住 → 确认 settings.xml 的阿里云镜像已生效；**两个本地仓库里都没有 `spring-kafka`，第 2 周必然要联网**，所以今天就要把网络这条路验通

---

## 6. 需要记录的环境快照（第 3 周压测要用）

| 项 | 值 |
|---|---|
| 宿主机 CPU / 内存 | 待填 |
| 宿主机系统版本 | 待填（本例为 Windows） |
| 虚拟机平台 | 待填（VMware / VirtualBox） |
| 虚拟机分配 vCPU / 内存 | 待填 |
| 虚拟机发行版 | 待填（Ubuntu 版本） |
| MySQL 版本 | 待填（`select version();`） |
| Redis 版本 | 待填（`redis-cli info server \| grep version`） |
| 访问方式 | SSH 端口转发（3307 / 6380） |
| JDK / Maven | 1.8.0_202 / 3.9.x |
| Spring Boot | 2.3.12.RELEASE |
