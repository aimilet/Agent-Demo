# 缓存一致性：当前保护机制与剩余竞态

更新日期：2026-11-03。对照源码基线 `178fa40`。本文按写入、回源、失效和恢复路径核对行为，不将 TTL、Lua 或单次数据库更新扩大为跨系统强一致性保证。

## 一、职责与风险总览

| 数据 | 权威位置 | 当前保护 | 剩余边界 |
| --- | --- | --- | --- |
| 订单状态、司机占用 | MySQL | 订单行锁、状态条件、司机主键占用，同事务提交 | Redis 入口仍影响可用性，需真实并发验证 |
| 订单超时 | MySQL | 保留待办、租约、代次、确认与重试 | 积压与阻塞 I/O 影响时效 |
| 创建订单发布 | MySQL outbox | 与订单、首次超时和创建结果共同保存，后台重试 | 不是 MySQL/Redis 跨存储事务 |
| 工单统计 | MySQL | 提交后双删、短 TTL、互斥重建、缓存故障回源 | 固定延迟不能覆盖任意慢回填 |
| 工单池 | MySQL 状态版本 | 临时全量发布、连续增量、回表与版本核对 | 热状态版本竞争、重建开销、跨页快照 |
| 城市编码 | MySQL | 空值哨兵；读到墓碑时不回填 | invalidate 尚无调用方，在途无条件 SET 可覆盖墓碑 |
| 聊天历史 | MySQL | 先提交、后缓存；窗口完整性与版本回填 | 跨层无统一事务，部分 Redis 异常仍会上抛 |
| 工具原文 | MySQL | 任务归属校验、提交后缓存、有界驻留 | 缓存 TTL 不等于持久化保留期限 |
| Token、验证码 | Redis | TTL 与业务校验 | 没有 DB 双写不等于不存在消费、冷却或恢复问题 |
| 用户名布隆 | MySQL + Redis 预筛选 | 命中后查 DB | 重建集合未就绪期间的漏报风险 |

## 二、统计缓存：延迟双删的适用范围

`TicketServiceImpl` 的 `ticket:statistics:<yyyyMMdd>` 每天只有一个 JSON 数据 key，另有重建锁。一次回源执行四次计数；数据 TTL 为二十至三十秒。

工单写入在当前事务保存工单状态与索引版本；`afterTicketMutation` 注册提交后的统计删除和索引同步。第一次删除成功后，`DelayedCacheEvictor` 安排五百毫秒后的第二次删除。

```text
读 R：缓存 miss → 数据库旧统计 ───────────────────→ 回填旧值
写 W：                    事务提交 → 第一次删除 → 第二次删除
```

重建锁只序列化统计读取，不锁住工单写入，所以不能防止上面的旧值回填。第二次删除可清除部分迟到结果；若 R 比第二次删除更慢，仍会短时陈旧。进程内延迟任务也不具有可靠投递语义。

`getCachedTicketStatistics` 或缓存加锁失败时返回原数据库统计路径；数据库自身失败直接上抛，不被当成缓存故障重复查询。写缓存或释放缓存锁失败不能覆盖已经取得的统计结果。

同一数据 key 只有最终一次写入的 TTL，不能用多个实例解释成多份缓存同时过期。这里是击穿与读写陈旧窗口，尚无多 key 雪崩实测。

详见 [互斥重建](learn/redis/04-cache-breakdown-mutex.md)、[随机 TTL](learn/redis/05-cache-avalanche-random-ttl.md) 和 [延迟双删](learn/redis/07-delayed-double-delete.md)。

## 三、城市编码：墓碑仍不能挡住在途 SET

`CityCodeUtil.getCityCode` 首次读到 `__TOMBSTONE__` 时查数据库但不回填。普通 miss 分支查完数据库后仍执行无条件 SET。

```text
A：GET miss → 查到旧编码，暂停
B：数据库变更 → 写入五秒墓碑
A：恢复 → 无条件 SET 旧编码，覆盖墓碑并写入七天 TTL
```

因此墓碑不是完整版本屏障，短 TTL 也仍依赖时间。`invalidate` 当前没有业务调用方，不能把预留方法等同于已接入的写入协议。城市管理写路径需要版本或令牌校验、原子条件回填和真实交错验证；本次业务修复未改该链路。

城市输入已统一 trim，key 与查询共用规范化值，名称/简称的 OR 也已分组。key 另外转小写，大小写比较仍须以实际数据库排序规则为准。不能声称带尾空格的城市名生成不同 key，也不能未经数据库验证就断言比较行为。

详见 [城市墓碑](learn/redis/08-city-code-tombstone.md)。

## 四、聊天历史：先提交、再做有条件回填

`MessageMemory.save` 先由 `MysqlMemory.append` 保存消息与偏好待办，外层检查点事务提交后才发布事件并追加 Heap、Redis。读取窗口先检查 Heap 完整性；Redis 数量不足时查 MySQL，不能因为缓存非空就停止补读。

回源前捕获 L1 与 L2 版本，耗时读取之后以版本条件回填：

```text
A：捕获版本 v → 读取数据库旧窗口
B：新批次提交 → 缓存追加并递增版本
A：校验当前版本 → 已变化则放弃回填，保留新缓存
```

版本校验与 Redis 替换在同一个 Lua 内执行。Heap 同样校验版本，避免优先读取的旧 L1 短路后续层。模型输入另外按任务关联、摘要覆盖游标读取权威历史，保持完整工具组。

这解决特定旧回填覆盖窗口，没有把 MySQL/Redis/L1 变成一个事务。跨实例 L1、clear、版本 key 过期后的代次复用和缓存异常仍需按具体路径评估。框架中的 Lease 与订单任务租约也不是同一套执行权。

详见 [Lease](learn/redis/09-lease-token.md)、[多层记忆](learn/redis/19-multi-level-cache.md) 和 [上下文](context-memory.md)。

## 五、抢单缓存与数据库约束

司机状态冷回填用 NX。`SET_STRING_IF_MATCH` 在一个脚本内比较期望订单并写入新值，替代旧 GET 后 SET；迟到释放不能清除另一笔占用。接单异常或结果未知时，`reconcileOwnedGrab` 先查数据库占用，无法核对则不盲目释放。

缓存仍可能丢失或产生暂时误判。最终一司机一单由 `sys_driver_order_slot` 的司机主键与本地事务保证：接单状态、司机占用和到达待办共同提交，终态与匹配释放共同提交。Redisson 续租仅减少同订单冲突，不代替这些约束。

提交后的缓存回调和解锁异常只记录事件，不把已提交结果改成失败。实际 MySQL 锁语义和 Redis 故障恢复尚未联调。

## 六、工单索引：版本与完整构建

工单变更与受影响状态的 SQL 版本共同提交。提交后的增量持有不可变工单状态，只在 READY 等于上一版本时推进；缺批次失效，冷增量不能建立完整标记，迟到版本不能覆盖更高版本。

全量按主键分页写临时 ZSet，SQL 版本和成员总数一致才发布。回表后再核对版本；状态变化、实体缺项或缓存错误回数据库分页。增量保留原到期时间，不能持续续期掩盖漂移。

版本仍是共享数据库写点，完整缓存查询也需要版本读取与实体回表。缓存索引的准确性与性能收益是不同问题，尚未进行吞吐和延迟测量。订单 GEO 没有同时获得这套完整索引协议。

详见 [工单池](learn/redis/23-ticket-pool-zset.md)。

## 七、确认和幂等不能靠普通 Hash 标记

新订单草稿、报价、确认 ID 与授权版本位于 `sys_chat_task`。明确反馈、工具配对、原文归档和确认消费在执行者短事务内保存。`markOrderReadyForCreate` 与 `createOrder` 都检查当前草稿已获明确授权。

订单创建还使用 `task_ + taskId` 或 HTTP 稳定键，并将订单、结果、首次待办与 outbox 共同提交。工单创建也有用户与稳定键映射。

`OrderSearchTool` 的 `readyForCancel` 仍是会话级检查标记，未绑定订单与费用快照，hasKey 与删除也不构成完整确认协议。服务端取消归属与状态校验已补齐，但不能把这份普通标记描述为报价授权。详见 [工具门禁](learn/redis/11-two-phase-confirm-token.md)。

## 八、如何核验

验证从具体时序出发：同司机双订单、待办写失败回滚、未知提交、旧释放、实例接管、旧 ACK、转交后旧客服、冷索引增量和漏版本。测试入口位于 `src/test/java/com/fancy/taxiagent/business/`；Lua 桥接包括三百零一条工单，覆盖跨页全量构建。

源码基线的 Java、协议和 Lua 回归已通过；真实 MySQL 测试跳过，Redis 命令使用内存替身。完整命令、数字与迁移见 [业务验收](business-consistency.md#验证与边界)。文档中的时序分析不自动等同于真实环境已复现。

资料来源：[MySQL 锁定读](https://dev.mysql.com/doc/refman/8.4/en/innodb-locking-reads.html)、[Redis Lua 原子执行](https://redis.io/docs/latest/develop/programmability/eval-intro/)、[Spring 事务](https://docs.spring.io/spring-framework/reference/data-access/transaction/programmatic.html)。
