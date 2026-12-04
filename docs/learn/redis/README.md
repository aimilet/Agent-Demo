# Redis 考点学习笔记

一个考点一篇文档，每篇回答三个问题：

1. **这个能力在本项目的哪个类、方法和调用路径生效？**
2. **为什么这么写** —— 当时否掉了哪些方案？
3. **边界在哪** —— 哪些是已修复的旧缺陷，哪些是仍然存在的坑？

当前总览见 [Redis/数据库应用清单](../../01-redis-application-points.md) 和 [缓存一致性](../../02-cache-consistency-race.md)。本轮同步统计、回填、确认、抢单、超时、幂等、工具缓存与路由内容，按 `178fa40` 的类和方法定位；原始规划可从 Git 历史追溯。

---

## 阅读约定

| 项 | 说明 |
|---|---|
| 路径基准 | 相对 Git 工作区根目录，优先使用源码链接与方法名；旧行号需重新核对 |
| 代码版本 | `feat/context-memory`，含 2026-11-03 业务一致性修复；以当前源码与集中验收为准 |
| 每篇结构 | 业务、当前数据流、代码入口、保证范围、验证与相关资料；不把旧实现当当前事实 |
| 验证命令 | 各篇末尾的 `redis-cli` 命令基于默认配置（`application.yaml` 的 `spring.data.redis.*`，Lettuce 连接池） |

### 基础设施现状

| 项 | 现状 |
|---|---|
| 客户端 | 常规缓存使用 StringRedisTemplate，分布式锁和布隆使用 Redisson；序列化与 key 类型按调用组件核对 |
| 连接池 | Lettuce，配置位于 application.yaml 的 spring.data.redis.lettuce.pool |
| 分布式锁 | Redisson（`pom.xml` 的 `redisson-spring-boot-starter`）自动装配，**项目里没有自定义 `RedissonConfig` 类** |
| Lua 脚本 | 通用脚本在 `util/RedisScripts.java`，创建发布与工单完整索引使用各自组件脚本 |
| Key 常量 | 常用 key 由 RedisKeyConstants 构造，工单日序列和临时 key 仍在所属组件组合 |

---

## 目录

### 一、登录态与验证码

| # | 文档 | Redis 考点 | 核心代码 |
|---|---|---|---|
| 01 | [共享 Session 与 Token](01-shared-session-token.md) | String 存登录态 + Set 反向索引 | `service/impl/TokenServiceImpl.java` |
| 02 | [验证码与发送冷却](02-email-code-cooldown.md) | 双 key TTL + 失败回滚 | `service/base/EmailCodeService.java` |

### 二、缓存三大经典问题

| # | 文档 | Redis 考点 | 核心代码 |
|---|---|---|---|
| 03 | [缓存穿透：布隆过滤器](03-cache-penetration-bloom.md) | Redisson `RBloomFilter` | `service/base/UserUsernameBloomFilterService.java` |
| 04 | [缓存击穿：互斥锁 + 双检](04-cache-breakdown-mutex.md) | 分布式锁重建热点 key | `service/impl/TicketServiceImpl.java` |
| 05 | [随机 TTL 与单 key 边界](05-cache-avalanche-random-ttl.md) | 当天统计击穿与通用雪崩的区别 | `TicketServiceImpl.cacheTicketStatistics` |
| 06 | [空值哨兵与状态预热](06-null-sentinel-and-prewarm.md) | 把「未知」与「已知的空」分开 | `CityCodeUtil` / `OrderGrabService` |

### 三、缓存一致性与竞态

| # | 文档 | Redis 考点 | 核心代码 |
|---|---|---|---|
| 07 | [延迟双删](07-delayed-double-delete.md) | 第二次删除兜住回填覆盖 | `service/base/DelayedCacheEvictor.java` |
| 08 | [墓碑机制](08-city-code-tombstone.md) | 命中墓碑不回填；在途 SET 仍有窗口 | `CityCodeUtil` |
| 09 | [Lease 令牌](09-lease-token.md) | 版本校验 + 原子回填 | `agentbase/memory/RedisMemory.java` |

### 四、原子操作与分布式锁

| # | 文档 | Redis 考点 | 核心代码 |
|---|---|---|---|
| 10 | [Lua 脚本总览](10-lua-scripts-overview.md) | 通用脚本原子性速查 | `util/RedisScripts.java` |
| 11 | [流程门禁、确认与幂等](11-two-phase-confirm-token.md) | 任务版本授权与取消 Hash 检查的区别 | `OrderTool`、`OrderSearchTool` |
| 12 | [会话锁的原子化](12-chat-lock-atomic.md) | `HSET` + `EXPIRE` 合并 | `agentbase/chatinfo/ChatManager.java` |
| 13 | [分布式锁：手写 vs Redisson](13-distributed-lock.md) | 误删他人锁、看门狗续期 | `service/base/RedisLock.java`、`RideOrderServiceImpl.withOrderLock` |

### 五、订单与司机（高并发核心）

| # | 文档 | Redis 考点 | 核心代码 |
|---|---|---|---|
| 14 | [司机抢单：Lua 与权威占用](14-grab-order-lua.md) | 预占、NX 冷回填与数据库一司机一单 | `OrderGrabService` / `DriverOrderStore` |
| 15 | [附近订单：GEO](15-nearby-order-geo.md) | `GEOSEARCH` 按距离排序 | `service/base/OrderGeoPool.java` |
| 16 | [司机在线心跳](16-driver-online-heartbeat.md) | 共享 GEO + 成员级 TTL | `service/base/DriverGeoIndex.java` |
| 17 | [可靠订单超时待办](17-order-timeout-delay-queue.md) | MySQL 租约、代次、失败重试与确认 | `OrderDelayQueue` / `OrderTimeoutJob` |

### 六、其它应用点

| # | 文档 | Redis 考点 | 核心代码 |
|---|---|---|---|
| 18 | [业务编号与创建幂等](18-global-unique-id-incr.md) | 工单 INCR、订单 MySQL 号段与稳定键 | `TicketServiceImpl` / `OrderIdAllocator` |
| 19 | [多级缓存 L1/L2/L3](19-multi-level-cache.md) | Heap → Redis → MySQL 逐级回填 | `agentbase/memory/` |
| 20 | [工具调用结果缓存](20-tool-response-cache.md) | callId 为 key 的三级缓存 | `agentbase/memory/ToolResponseMemory.java` |
| 21 | [任务计划路由缓存](21-llm-classification-cache.md) | 上下文指纹、计划校验与失效范围 | `ClassificationCache` / `ChatServiceImpl` |
| 22 | [滑动窗口限流](22-sliding-window-rate-limit.md) | ZSet + Lua 限流 | `service/base/ChatRateLimiter.java` |
| 23 | [工单池排序与完整版本](23-ticket-pool-zset.md) | 全量发布、连续增量与 SQL 版本验证 | `TicketPoolIndex` / `TicketPoolRevisionStore` |
| 24 | [用户位置 Hash](24-user-location-hash.md) | Hash 存结构化小对象 | `UserServiceImpl.saveUserLocation` |
| 25 | [Agent 的 HITL 等待确认](25-agent-hitl-state.md) | MySQL 任务确认、可靠事件与恢复 | `OrderAgent` / `ChatTaskStore` |

---

## 建议阅读路径

**按认知递进**（对应 `docs/02` 的演练顺序，每一步都让上一步的缺陷暴露出来）：

```
04 击穿互斥锁  →  07 延迟双删  →  08 墓碑  →  09 Lease 令牌
（先有回填）      （加删除还不够）  （别猜时间） （回填本身是破坏性的）
```

**按面试高频度**（简历上最常被追问的几个）：

```
14 抢单 Lua  →  13 分布式锁  →  15 GEO  →  17 延迟队列
→  04 击穿  →  09 Lease  →  10 Lua 总览
```

**按 Redis 数据结构**（想复习"什么场景用什么结构"）：

| 结构 | 本项目用在哪 |
|---|---|
| String | 01 Token、02 验证码、05 随机 TTL、06 哨兵、18 唯一 ID、21 分类缓存 |
| Hash | 11 取消检查、12 会话关闭标记、16 心跳、24 用户位置；新订单确认与 HITL 保存于 MySQL |
| Set | 01 Token 反向索引 |
| ZSet | 22 限流窗口、23 工单池排序（+ 15/16 GEO 的底层）；17 当前使用 SQL 可靠待办 |
| List | 19 聊天历史 L2、09 回填暂存 |
| GEO | 15 附近订单、16 司机位置池 |
| Lua | 10 总览（抢单 / 限流 / 锁释放 / 版本校验 / 成员级清理） |
| 布隆过滤器 | 03 用户名防穿透（Redisson） |

---

## 未实现的考点

以下是当前未接入的独立业务能力，组件内部使用同类命令不等于业务功能已经存在：

| 考点 | 证据 |
|---|---|
| BitMap 出勤签到 | 全项目无 `setBit` / `bitCount` / `BITFIELD` 调用 |
| ZSet 排行榜 | 无业务排行榜；ZSet 用于限流、工单池与 GEO 底层 |
| HyperLogLog UV/DAU | 无 `pfAdd` / `pfCount` 调用 |
| Pub/Sub 实时推送 | 无 `convertAndSend` / `RedisMessageListenerContainer` |
| 独立权限缓存 | 没有独立权限数据 key；切面读取 Token 上下文，业务另核对对象与角色 |
| Token 滑动续期 | `TokenServiceImpl` 设固定 TTL，读取时不刷新（**注意**：`ChatManager.java:62` 续的是会话 key，不是 token） |
| 接口幂等（通用机制） | 未引入通用切面；创建订单与工单已使用数据库稳定键及事务结果，见 [业务一致性](../../business-consistency.md) |

---

## 与原始文档的关系

| 原始文档 | 现状 | 本系列的处理 |
|---|---|---|
| `docs/01-redis-application-points.md` | 当前缓存/数据库职责、接单、超时、索引、模型与创建幂等 | 作为全局入口，各主题按实际调用链展开 |
| `docs/02-cache-consistency-race.md` | 已实现的保护与统计、城市、跨层缓存、GEO、取消检查等剩余窗口 | 不把墓碑存在、TTL 或一次 Lua 当全链路保证 |

> Agent 路由、任务隔离与协作见 [Agent 学习目录](../agent/)。迁移、回归与真实环境边界见 [业务一致性修复](../../business-consistency.md)。
