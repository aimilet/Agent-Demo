# Lua 脚本：八个通用脚本与业务发布协议

更新日期：2026-11-03，源码基线 `178fa40`。通用脚本位于 [RedisScripts](../../../src/main/java/com/fancy/taxiagent/util/RedisScripts.java)。订单发布和工单索引使用所在组件的专用脚本，本章不把通用数量说成项目全部脚本数量。

## 一、为什么使用脚本

应用执行 GET → 判断 → SET 时，另一请求可以插入中间。Lua 把依赖读取结果的分支和写入放在一次 Redis 执行中，减少往返并阻止其他命令插入。

原子性只覆盖脚本内部。脚本前后还有数据库、回源、事件和网络调用；Lua 成功不代表订单已经提交。脚本执行也占用 Redis 执行线程，不能随意增加大循环。

## 二、当前通用脚本

| 脚本 | 原子范围 | 调用方 | 不承担的职责 |
| --- | --- | --- | --- |
| HASH_SET_WITH_EXPIRE | Hash 字段写入与过期 | `ChatManager.lockChat` | 会话模型执行互斥 |
| RELEASE_LOCK_IF_MATCH | 比较 token 后删除 | `RedisLock`、统计重建锁释放 | 阻止过期持有者写数据库 |
| SET_STRING_IF_MATCH | 比较期望值后写新值与 TTL | `OrderGrabService` | 判断数据库未知提交结果 |
| APPEND_WITH_VERSION_BUMP | 历史追加、版本与尾部窗口维护 | `RedisMemory.append` | MySQL/Redis 跨层事务 |
| OVERWRITE_IF_VERSION_MATCH | 版本核对与暂存窗口替换 | `RedisMemory.overwriteIfLeaseValid` | 历史完整性和来源授权 |
| GRAB_ORDER_ATOMIC | 订单可接、司机空闲与临时预占 | `OrderGrabService.tryGrab` | 最终订单归属与司机唯一占用 |
| SLIDING_WINDOW_RATE_LIMIT | 清旧成员、计数、准入与记录 | `ChatRateLimiter.tryAcquire` | 整个任务的总调用费用 |
| CHECK_DRIVER_ONLINE | 过期心跳核对与 GEO/Hash 清理 | `DriverGeoIndex` | 主动全量清理所有离线成员 |

表中的八个名字均可在当前源码找到。订单锁来自 Redisson，不能把 Redisson 的持有者、重入及续租协议等同于普通 `RELEASE_LOCK_IF_MATCH`。

## 三、司机预占如何原子释放

`SET_STRING_IF_MATCH` 的关键代码：

```lua
if redis.call('GET', KEYS[1]) ~= ARGV[1] then return 0 end
redis.call('SET', KEYS[1], ARGV[2], 'EX', ARGV[3])
return 1
```

KEYS[1] 是司机临时位；ARGV[1] 是本次期望订单，ARGV[2] 是权威核对后的占用或空闲哨兵，ARGV[3] 是过期秒数。旧 A 单的释放遇到 B 单预占时不匹配，返回零。

先 GET 比较、再在 Java 中 SET 仍有窗口。反过来，原子比较也不能判断数据库到底提交了没有；异常路径必须先查 `DriverOrderStore.current`，不能一律写空闲。

## 四、组件内的专用脚本

| 组件 | 脚本 | 用途 |
| --- | --- | --- |
| `OrderCreationPublisher` | PUBLISH | 发布订单状态和 GEO；不再保存权威超时排期 |
| `TicketPoolIndex` | APPLY | 只接续完整 READY 版本，漏批次失效，保留原过期时间 |
| `TicketPoolIndex` | PUBLISH | 核对临时成员总数，不回退更高版本，原子发布完整集合 |

这些脚本配合 MySQL outbox 或状态版本。Redis 发布失败后，订单 outbox 可以重试；工单缓存与 SQL 版本不匹配时重新构建或回数据库查询。

订单超时使用 `OrderDelayQueue` 的 SQL 领取与确认，没有继续使用“ZREM 即完成”的脚本协议。

## 五、Key、类型与 Cluster 边界

多 key Lua 在 Redis Cluster 中要求同槽。工单池键包含字面量 `{ticket-pool}`，临时 key 也保留该标签。抢单订单状态和司机占用按不同 ID 组织，当前未证明具备同槽分区，不能直接声称可迁移到 Cluster。

脚本运行时报错不自动撤销之前已经完成的 Redis 写入。工单增量先核对 key 类型，发布核对成员总数；仍要限制参数、循环规模和临时集合寿命，避免长脚本拖慢其他请求。

普通 GET 不刷新 TTL。某条读路径是否续期要检查它是否显式执行 EXPIRE，不能仅因为“命中缓存”就推断续期。

## 六、验证方式与证据

`BusinessLuaBridgeTest` 生成生产 Java 的实际 KEYS/ARGV，`src/test/test_business_lua.py` 使用环境已有 Lua 动态库执行当前脚本。覆盖司机预检、迟到释放、冷增量、连续版本、漏批次、旧版本与三百零一条工单的完整发布。

这验证真实 Lua 语法、分支与 Java 参数协议，Redis 命令仍是内存替身；不能证明 Redis 服务故障、Cluster slots 或线上阻塞耗时。真实环境应另观察命令耗时、SCRIPT 缓存失效和跨实例竞争。

相关说明：[抢单](14-grab-order-lua.md)、[分布式锁](13-distributed-lock.md)、[工单完整索引](23-ticket-pool-zset.md)、[业务验收](../../business-consistency.md#验证与边界)。

官方来源：[Redis 脚本原子性与阻塞语义](https://redis.io/docs/latest/develop/programmability/eval-intro/)、[Redis Cluster 多 key 约束](https://redis.io/docs/latest/operate/oss_and_stack/reference/cluster-spec/)、[MySQL 锁定读](https://dev.mysql.com/doc/refman/8.4/en/innodb-locking-reads.html)。
