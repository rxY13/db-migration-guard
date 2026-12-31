# 迁移卫士 · db-migration-guard

[![双库验证](https://github.com/rxY13/db-migration-guard/actions/workflows/ci.yml/badge.svg?branch=main)](https://github.com/rxY13/db-migration-guard/actions/workflows/ci.yml)
[性能与验收](docs/BENCHMARK.md) · [手机长图](docs/images/mobile.png) · [解析测试](src/test/java/guard/ScanTest.java) · [集成测试](src/test/java/guard/GuardTest.java)

**回滚脚本执行成功，数据库结构就恢复了吗？** 比如新增一列时顺手建了一个邮箱索引，回滚时只删了列。两段 SQL 都能执行，索引却留了下来。

迁移卫士在独立沙盒里依次运行变更、样本和回滚脚本，逐项比对前后结构。通过的变更才能交给另一人复核。评审结论可以下载成离线 HTML，系统没有生产发布入口。

![迁移卫士工作台，左侧编写脚本，右侧查看风险分布、演练耗时和评审结果](docs/images/desktop.png)

## 快速上手

准备 JDK 21 和 Maven 3.9，在项目根目录运行以下命令。

```sh
mvn verify
java -jar target/db-migration-guard-1.0.0.jar --server.port=0
```

从日志的 `Tomcat started on port` 一行获取端口，打开 `http://127.0.0.1:端口/`。省略端口参数时使用 `PORT` 环境变量，默认值为 `18810`。评审记录默认保存在 `./data/guard.mv.db`。

| 登录账号 | 演示密码 | 权限 | 修改密码用的环境变量 |
|---|---|---|---|
| developer | developer-demo | 提交变更 | `GUARD_DEVELOPER` |
| dba | dba-demo | 批准或驳回 | `GUARD_DBA_REVIEWER` |
| admin | admin-demo | 提交变更、复核他人变更 | `GUARD_ADMIN` |

所有角色都能查看记录、导出报告。默认密码公开，仅限可信本机演示。请使用专用演练库和虚构数据，不要提交业务密钥或连接生产库。

## 三分钟复现一次回滚遗漏

1. 用 `developer` 登录，直接运行示例。它会增加城市列、写入样本、验证计数，再删掉城市列。结果应为**结构一致**。
2. 在变更脚本末尾追加 `CREATE INDEX ix_mail ON accounts(email);`，保留原回滚脚本。再次运行会看到**结构残留**，差异中包含 `+ INDEX accounts ix_mail`。
3. 在回滚脚本开头加入 `DROP INDEX ix_mail;`，重新提交。退出后用 `dba` 登录，批准修复后的记录并导出评审单。
4. 切回 `developer`，把变更脚本替换为 `DELETE FROM accounts;`，查看缺少 `WHERE` 的阻断提示。

| 结果 | 含义 | 可复核 |
|---|---|:---:|
| 结构一致 `PASS` | 脚本执行成功，演练前后元数据一致 | 是 |
| 结构残留 `DRIFT` | `+` 表示多出的对象，`-` 表示缺失的对象 | 否 |
| 执行失败 `ERROR` | 返回失败阶段和 SQLState，样本计数为零也会失败 | 否 |
| 静态拦截 `BLOCKED` | 缺少脚本、命中阻断规则或超出可执行范围，未进入沙盒 | 否 |

## 实现与边界

### 脚本预检

[Scan.java](src/main/java/guard/Scan.java) 分离原始字面量和规则匹配文本，处理嵌套块注释、行注释、成对引号、语句边界和括号层级。三段脚本原文合计最多 6,000 个字符，规范化后单句最多 800 个字符。

- **阻断**缺少回滚、显式锁表、正向删表或删列、非空补列缺少有效默认值等操作。更新和删除会检查外层 `WHERE`，即使带条件也不执行。
- **提醒**回滚删表删列的数据丢失风险、普通建索引的写入阻塞风险，以及布尔类型、自增和时间戳的方言差异。MySQL 5.7 仅做规则提示。
- **允许演练**简单建表、增删列、建删索引和回滚删表。标识符限普通英文字母开头的名称，类型限整数、布尔、时间戳和 `VARCHAR`。样本可以留空，支持带列名的单行 `INSERT` 和带可选等值条件的 `SELECT COUNT(*)`。跨 Schema 引用、事务控制、存储过程和其他复杂 SQL 不执行。

### 隔离与比对

[Sandbox.java](src/main/java/guard/Sandbox.java) 每次创建随机 Schema，基线是 `accounts(id BIGINT PRIMARY KEY, email VARCHAR(100) UNIQUE)`，预置 `id=1`。

- **H2** 每次新建私有内存库，连接关闭后销毁，避免多组演练共享改表锁。
- **PostgreSQL** 在同一事务里建基线、执行正向和逆向脚本、比较结构。比对结束或执行报错后统一撤销事务。搜索路径、1.5 秒锁等待上限和 5 秒语句超时仅在该事务内生效。

比对覆盖表、列顺序与属性、主外键、普通及唯一索引。H2 改表会重建约束索引，因此忽略其自动生成的名称，保留显式索引名。**结构一致只说明固定基线在上述范围内恢复**，不能证明业务数据可恢复或生产环境没有锁等待。

### 分权评审

[Guard.java](src/main/java/guard/Guard.java) 和 [Reviews.java](src/main/java/guard/Reviews.java) 使用 Spring Security 登录、角色校验和会话 CSRF 令牌。审批通过一条带状态及提交人条件的参数化更新完成。自审、重复审批或审批失败记录返回 `409`。

看板统计最近 50 条记录中的风险，耗时图展示其中最近 8 次实际演练。动态文本以纯文本显示，离线评审单对内容转义并通过内容安全策略禁用脚本。图表使用随仓库提供的 [ECharts](docs/ECharts-LICENSE)。

## 数据库与测试

默认 `mvn verify` 使用 H2 内存库。测试 PostgreSQL 时，先创建独立数据库 `db_migration_guard_test`，为测试账号授予连接、创建 Schema 和在 `public` 建表所需权限。测试会追加评审记录。

在 PowerShell 当前会话设置 `DB_PASSWORD`，将示例端口替换为本机测试实例端口。

```powershell
$env:DB_USER = 'guard'
$env:TEST_DB_URL = 'jdbc:postgresql://127.0.0.1:29674/db_migration_guard_test'
mvn verify
```

应用运行时读取 `DB_URL`，测试读取 `TEST_DB_URL`。两者均读取 `DB_USER` 和 `DB_PASSWORD`。启动时自动建评审表。回到 H2 测试时清空当前会话中的 `TEST_DB_URL`。

[持续集成](.github/workflows/ci.yml) 在 Ubuntu、Windows 运行 H2，在 Ubuntu 通过随机映射端口连接 PostgreSQL 17.12。

| 本机验收 | 通过 | 单次演练中位数 | 单次演练 P95 |
|---|---:|---:|---:|
| H2 2.3.232 | 100 / 100 | 4.35 ms | 6.94 ms |
| PostgreSQL 17.12 | 100 / 100 | 39.62 ms | 46.71 ms |

[查看压测口径、并发结果、重启检查和浏览器复现步骤](docs/BENCHMARK.md)
