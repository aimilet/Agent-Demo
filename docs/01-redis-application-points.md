# Redis 与数据库的业务应用清单

更新日期：2026-11-03。源码基线：`feat/context-memory` 的 `178fa40`。本文说明当前实现，代码入口按类和方法定位；部署和验收见 [业务一致性修复](business-consistency.md)。

## 一、职责分工

Redis 保存登录态、验证码和派生缓存，并提供抢单预检、限流及锁。MySQL 保存订单归属、司机唯一占用、超时待办、创建幂等、工单状态、聊天任务与执行权。MongoDB 保存路线，Elasticsearch 保存 FAQ 和原文检索索引。

| 业务需求 | 当前实现 | 代码入口 |
| --- | --- | --- |
| 共享登录态 | Token String 与用户 Token Set，固定过期时间 | `TokenServiceImpl` |
| 邮箱验证码 | 验证码与发送冷却分别设置 TTL | `EmailCodeService` |
| 用户名存在性预筛选 | Redisson 布隆过滤器，命中后仍查数据库 | `UserUsernameBloomFilterService` |
| 工单统计 | 每天一个 JSON 数据 key，20～30 秒 TTL、互斥双检、缓存故障回源 | `TicketServiceImpl.getTicketStatistics` |
| 工单统计失效 | 业务提交后删除，500 毫秒后再删 | `afterTicketMutation`、`DelayedCacheEvictor` |
| 抢单 | Lua 预占 + NX 冷回填 + 数据库司机占用与订单条件更新 | `OrderGrabService`、`DriverOrderStore` |
| 附近订单 | GEO 返回有上限的候选，回表验证可接状态 | `OrderGeoPool` |
| 司机在线 | GEO 位置与 Hash 心跳，查询时清理过期成员 | `DriverGeoIndex` |
| 订单状态操作 | Redisson 续租锁与数据库短事务，抢单零等待 | `RideOrderServiceImpl.withOrderLock` |
| 订单超时 | MySQL 待办、SKIP LOCKED、租约、代次、确认与重试 | `OrderDelayQueue`、`OrderTimeoutJob` |
| 工单池 | SQL 版本 + 临时 ZSet 完整发布 + 连续增量 | `TicketPoolIndex`、`TicketPoolRevisionStore` |
| 工单业务编号 | Redis 日序列与数据库唯一键 | `TicketServiceImpl.generateTicketId` |
| 创建重试 | MySQL 稳定键、参数指纹与已创建结果 | `OrderCreationStore`、`TicketCreationStore` |
| 聊天历史 | Heap → Redis → MySQL，有界尾部、完整性与版本回填 | `MessageMemory`、`RedisMemory` |
| 工具原文 | 按会话、任务、调用 ID 归档；有界缓存与分页回查 | `ToolResponseMemory`、`ToolRepPointerTool` |
| 路由缓存 | 上下文与本轮输入指纹，缓存路由结果 | `ClassificationCache` |
| 聊天频率 | 用户维度 ZSet 滑动窗口 | `ChatRateLimiter` |
| 同会话协作 | MySQL 邮箱执行权、可靠请求、任务隔离、只读专家并行 | `ChatMailbox`、`ChatTaskStore` |

统计缓存当前只有一个当天数据 key。随机 TTL 是写入参数，不能据此声称项目已经验证多 key 集中过期的雪崩治理。普通 GET 不续期，只有显式 EXPIRE 或重新写入才改变过期时间。

## 二、订单与司机

### P0-1：抢单预检与一司机一单

`GRAB_ORDER_ATOMIC` 检查订单待接单和司机空闲，再保存临时占位。Lua 成功之后，接单仍须进入数据库事务：

```text
司机认证 → 订单锁零等待 → Redis 预检
                          ↓
订单行锁 → 司机主键占用 → 订单条件更新 → 到达超时待办
                          ↓ 同一事务提交
                  状态缓存、占用缓存和 GEO 收尾
```

`sys_driver_order_slot.driver_id` 为主键，`order_id` 唯一且可空。不同订单不能让同一司机同时提交两笔占用。行程结束、取消和到达超时回池按匹配订单释放；待支付阶段不继续占司机。

冷回填使用 NX，迟到回源不能覆盖新预占。释放和修正用 `SET_STRING_IF_MATCH` 原子比较。未知提交先查权威占用，查不到可靠结果时不能盲目释放。入口仍依赖 Redis/Redisson，尚未提供完整的抢单故障降级接口。

详见 [司机抢单](learn/redis/14-grab-order-lua.md)。

### P0-2：附近待接订单与司机位置

`OrderGeoPool` 默认搜索约三公里内、最多二百条候选，按地理距离排序，再查订单状态。`total` 来自受限候选，不能解释为附近全量订单数，也不是道路可达性或全局最优派单。

接单、取消等提交后移出 GEO；位置参数可更新司机在线索引。GEO 的整体 TTL、冷增量完整性和旧成员仍有边界，回表过滤不能补出索引缺失的订单。

详见 [附近订单](learn/redis/15-nearby-order-geo.md) 和 [司机心跳](learn/redis/16-driver-online-heartbeat.md)。

### P0-3：可靠订单超时

超时任务已存入 `sys_ride_order_timeout`。首次待办与订单、创建幂等和 outbox 同事务保存；改期与状态、司机释放一起提交。

| 状态 | 默认截止 | 到期动作 |
| --- | --- | --- |
| CREATED | 创建后十五分钟 | 系统取消 |
| DRIVER_ACCEPTED | 接单后十分钟 | 释放司机并回到待接单池 |
| FINISHED_WAIT_PAY | 结束后三十分钟 | 保留账单并系统关单 |

工作器每轮最多领取一百项，默认每五秒轮询。领取保留记录，租约一百二十秒；处理时再次校验 owner、代次和有效租约，失败五秒后重试。改期或新实例接管后，旧确认不能删除新任务。

旧 ZSet 的“先 ZREM 再处理”方案已替换，不再将 Redis 删除成功等同于业务完成。当前采用可恢复的至少一次检查和状态条件更新，未承诺 exactly-once 或精确五秒触发。

详见 [可靠超时待办](learn/redis/17-order-timeout-delay-queue.md)。

## 三、客服、模型与记忆

### P1-1：路由缓存与调用额度

`ClassificationCache` 把上下文特征、上下文文本和本轮原话纳入指纹；“好的”在不同任务中不能仅按原话复用路由。`ChatRateLimiter` 控制普通聊天入口频率，邮箱另限制排队、活动运行、执行期限和调用额度。

同会话每轮可切换意图。复合请求只有 WEATHER、RULES、ORDER_QUERY 的独立 QUERY 专家可以并行，业务写步骤按依赖执行；每个专家读取自己的任务历史、摘要和工具原文。

详见 [会话邮箱](chat-mailbox.md) 与 [复合协作](learn/agent/04-bounded-coordination-and-order-idempotency.md)。

### P1-2：工单池完整索引

工单写入先锁工单行，权限检查和实际更新都校验当前处理人、原状态。状态或排序变化同事务递增受影响状态版本。

全量索引按主键每页二百五十六条构建临时 ZSet，核对 SQL 版本与成员总数才发布。冷增量不建立 READY；连续增量保留原到期时间，漏批次使标记失效。查询及回表后核对版本，缓存异常、版本不一致或实体缺项走数据库分页。

索引仍需轻量版本查询和实体回表，不是纯 Redis 查询。状态版本行存在共享写竞争，性能收益需实测。

详见 [工单索引](learn/redis/23-ticket-pool-zset.md)。

### P1-3：创建幂等与业务编号

| 入口 | 稳定身份 |
| --- | --- |
| HTTP 创建订单 | `Idempotency-Key` 经服务端构造的 `api_` 键 |
| Agent 创建订单 | `task_ + taskId`，同一订单任务复用 |
| HTTP 创建工单 | `Idempotency-Key` 经服务端构造的 `api_` 键 |
| Agent 创建工单 | 请求 ID、任务 ID、规范化参数生成的 `agent_` 指纹键 |

用户与稳定键共同隔离结果，同键同参返回原业务号，同键异参拒绝。业务编号唯一不等于请求幂等；工单日序列仍由 Redis INCR 生成，故障后序号恢复需核对数据库。

## 四、尚未实现与验证范围

未引入 Redis Stream 异步抢单落库、通用业务幂等切面、BitMap 签到、HyperLogLog 统计或 Redis Pub/Sub 推送。事件重连由 MySQL 邮箱提供，超时任务由 MySQL 待办提供。

2026-11-04 集中回归与分页专项共 216 项 Java 测试通过，包含 22 项真实 MySQL，失败、错误和跳过均为 0；32 项 JavaScript、20 项 Python 与四角色真实 Chrome 验收通过。本地库已保留数据升级，Redis/ES/模型接入、订单与工单真实 HTTP 已联调。部分回归和历史 Lua/评测协议仍使用替身，真实 Redis 压测、完整模型质量评测与性能测量尚未执行。

本地初始化包含二十八张业务表与一张城市代码表；已有库须按顺序执行九个迁移脚本。见 [本地启动](local-development.md) 和 [迁移清单](context-memory.md#数据迁移与验证)。

资料来源：[MySQL 锁定读与 SKIP LOCKED](https://dev.mysql.com/doc/refman/8.4/en/innodb-locking-reads.html)、[Redis Lua](https://redis.io/docs/latest/develop/programmability/eval-intro/)、[Redisson 锁](https://redisson.pro/docs/data-and-services/locks-and-synchronizers/)。
