# 后端 MySQL 集成测试

需要 JDK 25、MySQL 8（建议 8.4）和 Maven 3.9，或使用仓库里的 Maven Wrapper。以下命令在 `team-work-backend` 下运行。只使用测试实例和测试账号，不要指向业务环境。

## 测试账号与连接

- 通过环境变量 `DB_USERNAME`、`DB_PASSWORD` 提供测试凭据；本地也可以在未纳入版本控制的 `db.local.properties` 中配置同名字段。不要提交密钥。若已设置 `SPRING_DATASOURCE_USERNAME` / `SPRING_DATASOURCE_PASSWORD`，Spring 会优先使用它们。
- 默认使用 `127.0.0.1:3306`。非默认端口或 CI 服务通过 `SPRING_DATASOURCE_URL` 配置单主机 `jdbc:mysql://host:port/database?...`。原库名不会被用作测试库，无需预建或清空 `teamwork_test`。
- 测试账号须能在 `teamwork_it_` 前缀下创建、迁移、读写并删除临时库。没有建库权限时启动失败，不回退到共享库。仅在支持数据库级通配授权的**测试实例**上，管理员可为已创建的独立账号按下例限定范围（注意下划线转义；主机按实际账号修改）：

```sql
GRANT SELECT, INSERT, UPDATE, DELETE, CREATE, ALTER, DROP, INDEX, REFERENCES
ON `teamwork\_it\_%`.* TO 'teamwork_ci'@'127.0.0.1';
```

连接串仅转发常见编码、TLS 和超时等选项（白名单见 [IsolatedMySql.java](src/test/java/com/teamwork/backend/IsolatedMySql.java)）。测试连接忽略 URL 中的自动建库开关并统一把 JDBC 和 MySQL 会话时区设为 UTC+8，避免海外 CI 上的时间戳误判为超时；不修改服务器全局设置。不要把凭据或初始化 SQL 放入 JDBC URL。远程连接按环境配置 TLS。

## 运行

Windows PowerShell（已配置测试账号）：

```powershell
# 如本地 MySQL 不是默认的 3306，按实际端口选择性设置：
# $env:SPRING_DATASOURCE_URL='jdbc:mysql://127.0.0.1:13306/teamwork_test?characterEncoding=utf8&serverTimezone=Asia/Shanghai&sslMode=PREFERRED'
.\mvnw.cmd test
.\mvnw.cmd '-Ddraft.publish.transaction.verify=true' test
```

Linux / CI（注入测试账号和数据库地址后；也可以用 `sh mvnw` 代替 `mvn`）：

```sh
mvn test
mvn -Ddraft.publish.transaction.verify=true test
mvn -Dtest=MySqlIsolationTest,DraftFlowTest test
```

默认会跳过显式开启的发布事务测试；第二条命令会把它一并跑完。并行任务可以使用同一个测试实例，但请使用不同的工作目录，避免 Maven 同时写同一份 `target/`。

## 隔离与回归

只有测试类路径加载隔离初始化器。每个 Spring 上下文独占一个 `teamwork_it_<32 位随机十六进制>` 库，Flyway、Hikari 和应用使用同一新库。缓存的上下文仍依赖原用例的事务回滚；会提交数据的发布事务用例使用独立上下文。正常关闭时只清理本上下文成功新建的库，不按前缀批量清理。若进程被强制结束，可能留下临时库，需先核实归属和作业状态再处理。

[MySqlIsolationTest](src/test/java/com/teamwork/backend/MySqlIsolationTest.java) 在自建的临时库提交一支团队，把下一个上下文的连接配置指回这个库，验证新上下文从空团队表开始、原团队不变，且新库在关闭时被回收。

## 任务时间口径

新建任务、任务动态、评论和站内通知的创建时间统一按 `app.team.time-zone`（默认 `Australia/Perth`，UTC+8）写入和展示，不依赖 JVM 默认时区。接口保持原有的无时区本地时间格式。历史 `DATETIME` 没有记录原服务器时区；升级不会猜测偏移或批量改写旧数据。若曾以不同时区运行，需根据实际部署时区和时段核实历史记录，不能对全表统一加减 8 小时。
