# 工单统计缓存：互斥重建、双检与故障回源

更新日期：2026-11-03。入口为 [TicketServiceImpl.getTicketStatistics](../../../src/main/java/com/fancy/taxiagent/service/impl/TicketServiceImpl.java)，锁组件为 [RedisLock](../../../src/main/java/com/fancy/taxiagent/service/base/RedisLock.java)。

## 一、当前业务与数据

后台仪表盘从工单表统计待分配、处理中、当日创建和当日完成。一次回源执行四次 selectCount，同一热点 key 失效时会引发并发回源。

| Key | 类型 | 过期 | 用途 |
| --- | --- | --- | --- |
| `ticket:statistics:<yyyyMMdd>` | String JSON | 二十至三十秒 | 当天四项统计快照 |
| `ticket:statistics:lock:<yyyyMMdd>` | String token | 五秒 | 重建互斥锁 |

每天只有一个统计数据 key，锁 key 不是第二份业务数据。命中 GET 不会自动刷新数据 TTL。

## 二、读取路径

```text
GET 统计
  ├─ 命中 → 返回
  └─ miss → 尝试重建锁
             ├─ 获锁 → 再 GET
             │          ├─ 已命中 → 返回
             │          └─ 仍 miss → 查四项统计 → 写缓存 → 返回
             └─ 未获锁 → 最多三次等待，每次六十毫秒后重读
                          └─ 仍 miss → 直接查数据库
```

第一次 GET 到获锁之间可能已有其他实例重建，所以拿锁后必须双检。锁未获取时只短暂等待，不无限阻塞请求。

解锁通过 `RELEASE_LOCK_IF_MATCH` 原子比较持有者 token 后删除，迟到释放不能删掉新持有者的锁。五秒租期仍可能在慢查询期间过期，它主要减少重复重建，不保证任意负载下只出现一次数据库统计。

## 三、异常如何处理

| 分支 | 当前行为 |
| --- | --- |
| 缓存 GET 或加锁失败 | 包装为专用缓存异常，回原数据库统计路径 |
| 缓存 JSON 无法解析 | 删除脏缓存后按未命中处理；删除失败也回数据库 |
| 数据库查询失败 | 原错误向上抛出，不当作缓存故障再查一遍 |
| 写缓存失败 | 保留本次已查询结果，记录异常 |
| 释放缓存锁失败 | 记录事件，不覆盖已取得的统计结果 |

`StatisticsCacheUnavailable` 仅区分缓存错误，避免 catch 所有 RuntimeException 后把数据库失败误判为降级触发。

## 四、写入与一致性

工单变更的统一入口是 `afterTicketMutation(ticketId, previousStatus)`。它在事务内保存索引版本，提交后删除统计缓存并安排五百毫秒后的第二次删除。事务回滚不执行缓存收尾。

重建锁没有锁住业务写方，不能消除“读到旧统计、写方提交并删除、读方再回填”的窗口。双删与短 TTL 限制部分陈旧时间，固定延迟不覆盖任意慢请求。

## 五、性能与验证边界

热点压力最终可能回落到数据库，五秒锁过期或未获锁后的回源仍会重复查询。当前未进行真实吞吐和延迟测量，不能把互斥重建写成已消除击穿或取得某个优化百分比。

`BusinessTicketTest` 覆盖缓存失联回源、数据库错误不重复查询及提交后缓存失败。Java 的数据库和 Redis 为替身；真实数据库、Redis 故障与压力测试仍待执行。

相关内容：[随机 TTL](05-cache-avalanche-random-ttl.md)、[延迟双删](07-delayed-double-delete.md)、[业务验收](../../business-consistency.md#验证与边界)。官方来源：[Redis SET](https://redis.io/docs/latest/commands/set/)、[Redis Lua](https://redis.io/docs/latest/develop/programmability/eval-intro/)。
