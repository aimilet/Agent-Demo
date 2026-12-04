# 订单、抢单与客服一致性修复

更新日期：2026-11-04。保留 2026-11-03 的修复及历史回归记录；本轮已升级本地库，执行真实业务、数据库与前端联调。

本次修复订单授权、同司机跨订单并发、超时任务丢失、客服旧处理人写入、创建工单重复和不完整工单索引。沿用现有 MySQL、Redis、Redisson 与 Spring 事务，不增加依赖或拆分服务。

## 订单授权与接单事务

支付接口从令牌取得付款用户，实际更新带上订单用户条件。取消身份由服务端 UserRole 决定：乘客只取消自己的订单，司机只取消自己承运的订单，管理员可执行平台取消；请求体不再声明 cancelRole。系统超时取消只由内部工作器调用。接口见 [业务协议](../src/main/resources/api/business-consistency.md)。

[DriverOrderStore](../src/main/java/com/fancy/taxiagent/service/base/DriverOrderStore.java) 以 driver_id 为主键保存当前未结束订单。接单先锁当前订单行，再条件占用司机行；订单更新、司机占用和到达检查一起提交。结束行程、取消与超时回池在同一事务内释放匹配占用。任何一项失败全部回滚，不能留下一笔未提交订单的司机位。所有实例须同时接入新事务路径。

Redis Lua 继续做快速预检与临时司机位。冷回填使用 NX；回滚与释放用比较后写入的 Lua，不使用 GET 后 SET。缓存判断即使失准，数据库仍拒绝第二笔同司机订单。提交结果未知时先核对权威占用，不能直接释放。缓存收尾在提交后执行，失败不改变已提交结果。

抢单只尝试一次订单锁，锁被占用时立即返回业务冲突，避免失败请求等待三秒。其他订单动作保留三秒等待。Redisson 使用看门狗续租；订单与司机约束仍以数据库为准。解锁直接核对持有者，异常只记录事件，不覆盖已提交结果或原始事务错误。MongoDB 轨迹处理和计价仍在数据库事务外进行。

认证和业务日志不输出 Token、订单详情、目的地地址与坐标，取消和工单升级原因仅记录长度。工单工具异常只记录类型，不把可能包含业务原文的异常消息写入日志。

## 可靠订单超时待办

[OrderDelayQueue](../src/main/java/com/fancy/taxiagent/service/base/OrderDelayQueue.java) 保留现有组件入口，待办改存 sys_ride_order_timeout。一笔订单只有一个检查，安排或改期递增 generation；领取也递增代次并生成 owner 与租约，领取不会删除任务。

```text
待执行 -> 领取（代次、owner、租约） -> 订单事务核对执行权 -> 完成确认
                 |                         |
                 + 崩溃：租约到期后接管     + 失败：保留任务并延后重试
```

任务改期或新实例接管后，旧确认与旧重试不能删除或覆盖新任务。工作器先在订单事务内锁定订单，再核对并锁住任务；超时取消、回池、司机释放和下一次截止一起提交。创建订单的首次待办同订单与创建 outbox 一起提交，Redis 发布只负责状态缓存与 GEO。

默认无人接单 15 分钟、未到达 10 分钟、未支付 30 分钟；每五秒最多领取 100 项，租约 120 秒，失败五秒后重试。截止使用订单状态的原始锚点时间，重试不延长业务期限。已删除订单的本次领取可以确认清理。当前不承诺强制中止底层阻塞 I/O。

## 客服写入与索引

创建工单要求稳定键：HTTP 使用 Idempotency-Key，Agent 根据真实请求、任务和规范化参数生成。sys_ticket_creation 的用户与键共同唯一，参数指纹不同则拒绝复用。实际工单、初始消息、创建结果与索引版本在同一事务提交；失败回滚，未知提交可用原键核对。

Agent 订单使用 `task_ + taskId`，同一订单任务可跨反馈请求核对原结果；Agent 工单使用请求 ID、任务 ID 和规范化参数的 `agent_` 指纹键，同请求同参数重试复用，新的用户消息可以创建独立工单。HTTP 两种创建均要求稳定 Idempotency-Key，经服务端注入 `api_` 存储身份。工具 callId 不承担创建幂等。

所有客服变更先读 FOR UPDATE，权限检查与状态更新留在同一工单行锁内。实际 UPDATE 再带上原状态和原处理人。转交后旧客服不能处理，已完结工单不能继续回复或解决；空处理人的再分配使用安全比较。

[TicketPoolRevisionStore](../src/main/java/com/fancy/taxiagent/service/base/TicketPoolRevisionStore.java) 保存各状态的版本。一次变更最多增加旧、新两个状态版本，并按状态顺序锁行。提交后增量使用不可变的新状态，只有缓存已有完整索引且版本连续时才推进标记；冷增量不能建立 READY，漏批次使完整标记失效。

全量重建按主键分页到临时 ZSet，核对 SQL 版本与临时成员总数后原子发布。回表后再次核对版本。版本变化、缓存错误或不完整页使用原数据库分页，不返回半份索引。固定宽度主键使时间相同的排序与数据库 id 倒序一致。增量保留完整索引的原到期时间，不续期掩盖漂移。

工单统计仍是每天一个 JSON 数据 key，TTL 20～30 秒，配合互斥重建和提交后延迟双删。纯缓存读取或加锁失败使用原数据库统计路径；数据库自身失败不会被当成缓存故障再次查询。提交后缓存回调异常不会把工单创建结果伪装成失败。

## 部署迁移

新库使用 [init.sql](../src/main/resources/sql/init.sql)。已有库在前八个脚本之后执行 [V20261103_06_business_consistency.sql](../src/main/resources/sql/migrations/V20261103_06_business_consistency.sql)，应用不自动改库。

当前 init.sql 定义 28 张业务表，bus_citycode.sql 另建 1 张城市代码表。已有数据卷不自动重跑初始化，按 [九个迁移脚本](context-memory.md#数据迁移与验证) 处理尚未应用部分；全新库已导入完整初始化时，不重复套用这些迁移。

升级前只读检查历史一司机多单：

```sql
SELECT driver_id, COUNT(*) AS active_count
FROM sys_ride_order
WHERE is_deleted=0 AND driver_id IS NOT NULL AND order_status IN (20,30,40)
GROUP BY driver_id HAVING COUNT(*) > 1;
```

存在冲突时先核对并处理原业务数据，不能随机保留一笔；占用表初始化会用唯一键拒绝冲突。迁移给已有待接单、待到达和待支付订单保存一次立即核对任务，工作器按实际配置重新计算截止。上线时统一切换所有业务写实例，旧版本不会维护新约束。工单池使用新的同槽键命名，首次访问重建完整索引。

HTTP 工单客户端需要发送稳定幂等头，重试复用同一键，主动新建另一张工单使用新键；取消请求删除 cancelRole 字段。2026-11-04 已经备份并升级本地验收库，原有 694 条城市代码保留；没有操作生产数据库。

## 验证与边界

2026-11-04：最后一轮完整集中回归共 44 类 216 项 Java 测试通过，失败、错误和跳过均为 0，含 22 项真实 MySQL；32 项 JavaScript 与 20 项 Python 回归通过。覆盖参数未派发时可纠正、创建结果未知仍隔离及用户反馈模型角色。

真实 Java HTTP 已验证同键订单复用、同司机跨订单并发只接一笔、行程与模拟支付、跨用户付款拒绝、工单重复创建去重及转交后旧处理人拒绝。账号与工单列表修正了无分页插件时总数为 0、整页重复的问题，使用显式 COUNT + LIMIT，排序补充主键。真实浏览器已检查四角色全部页面、桌面和手机布局。

2026-11-03 集中验收：42 个 Java 测试类共 205 项，190 项通过、15 项真实 MySQL 测试跳过，失败与错误均为 0；其中本轮业务专项 7 类共 27 项，23 项通过、4 项真实 MySQL 测试跳过。4 项客户端协议测试、6 项实际 Lua 脚本测试通过，离线 package 成功生成应用 JAR。已核对新存储类、业务协议、迁移和配置进入 JAR，并与当前源码资源一致。

```bash
mvn -o -q -Dtest='ContextMemory*Test,ChatMailbox*Test,ChatTask*Test,ChatCoordination*Test,OrderCreation*Test,Rag*Test,Business*Test' package
python3 -B -m unittest discover -s src/test -p 'test_llm_judge_protocol.py' -v
python3 -B -m unittest discover -s src/test -p 'test_business_lua.py' -v
```

Java 业务回归保留生产服务、SQL、MyBatis 条件与 Spring 事务生命周期，数据库连接及外部服务为替身。BusinessLuaBridgeTest 生成实际 Java 参数；Python 使用环境已有 Lua 动态库执行实际脚本，Redis 命令是确定性替身，不代表真实 Redis 服务。缺少原生库时相应测试跳过。索引报文包含 301 条工单，覆盖跨页完整构建。

BusinessMysqlTest 提供七项可选真实 MySQL 测试，覆盖原四项事务场景与三项账号/工单实际 Mapper 分页及边界验证；沿用 TAXIAGENT_MAILBOX_TEST_MYSQL_URL / USER / PASSWORD 与 ALLOW_DDL=YES 授权，只建立和清理随机隔离库。本轮七项全部通过；未配置连接时按设计跳过，不能用替身测试推导真实数据库锁语义或吞吐、延迟收益。

真实支付网关、通知推送、其他工单动作的请求幂等和历史待办/幂等记录清理未在本次扩展。工单编号仍沿用原 Redis 日序列与数据库唯一键，Redis 丢失该序列后的编号恢复仍需业务核对。

## 资料来源

- [MySQL 锁定读](https://dev.mysql.com/doc/refman/8.4/en/innodb-locking-reads.html)：短事务行锁与 SKIP LOCKED 领取。
- [Redis 脚本](https://redis.io/docs/latest/develop/programmability/eval-intro/)：原子性覆盖脚本内部，外部回填与 SQL 另行协调。
- [Redisson 锁](https://redisson.pro/docs/data-and-services/locks-and-synchronizers/)：看门狗续租与显式 leaseTime 的行为。
- [Spring 编程式事务](https://docs.spring.io/spring-framework/reference/data-access/transaction/programmatic.html)：使用同一数据源参与业务提交与回滚。
