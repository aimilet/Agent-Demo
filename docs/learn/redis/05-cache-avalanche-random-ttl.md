# 随机 TTL：通用雪崩原理与当前单 key 边界

更新日期：2026-11-03。当前 TTL 写入位于 [TicketServiceImpl.cacheTicketStatistics](../../../src/main/java/com/fancy/taxiagent/service/impl/TicketServiceImpl.java)。

## 一、先区分业务场景

| 问题 | 触发方式 | 当前项目关系 |
| --- | --- | --- |
| 穿透 | 持续查询不存在的对象 | 用户名布隆、订单不存在哨兵 |
| 击穿 | 一个热点 key 失效，多个请求同时回源 | 当天工单统计 |
| 多 key 集中过期 | 多份缓存相近时间失效，回源集中 | 通用雪崩场景，本项目尚无实测证据 |
| 缓存服务整体故障 | 大量请求丧失缓存路径 | 随机 TTL 不能解决，需要按入口检查异常行为 |

工单统计每天只有一个 JSON 数据 key，包含四项指标。四项指标不是四个独立缓存 key；重建锁也不计为第二份业务数据。

## 二、当前实现

```java
long ttl = TICKET_STATS_CACHE_BASE_SECONDS
        + ThreadLocalRandom.current().nextInt(TICKET_STATS_CACHE_JITTER_SECONDS + 1);
```

基准二十秒，抖动零至十秒，最终 TTL 为二十至三十秒。`cacheTicketStatistics` 用一次 SET 保存 JSON 和过期参数；命中读取不续期。

多个实例写同一个 key 时，只存在最终一次写入的值和 TTL：

```text
实例 A：SET 当天统计，TTL=20
实例 B：SET 同一 key，TTL=28
结果：一个数据 key，最终 TTL 取 B 的写入
```

这不会产生两份按各自时间过期的统计缓存，不能据此说明随机 TTL 已打散多实例缓存的“集体过期”。

## 三、随机 TTL 什么时候有用

对于多个独立、批量建立的热点 key，随机 TTL 可以分散到期时间。还需要核对批量写入、访问分布、缓存容量和回源限制；单看存在多个 key 或设置固定 TTL，不足以证明发生了雪崩。

当前统计链路依靠互斥重建、双检和短暂等待减少热点重复回源。纯缓存读或加锁失败走数据库统计，数据库自身失败仍直接报告。Redis 整体不可用时，Token、抢单预检等其他入口有自己的依赖，不能套用统计接口的降级行为。

## 四、一致性与容量是另一组问题

提交后删除、五百毫秒后的第二次删除处理旧值回填窗口，与随机 TTL 的过期分散职责不同。固定延迟和 TTL 都不能证明任意慢请求下强一致。

未获锁请求最终直查数据库，降级仍可能把压力集中到数据库。当前没有真实雪崩事故复现、QPS、数据库负载或延迟对照数据。

## 五、如何核验

先确定一个日期的数据 key，分别观察读写与 TTL；普通 GET 前后比较 TTL，应只随时间减少。构造多个实例重建同一个 key，核对最终只保留一份 JSON。

真实环境的故障或压测要使用隔离服务，本轮文档核对没有执行这些动作。离线测试与集成边界见 [业务验收](../../business-consistency.md#验证与边界)。

相关内容：[统计互斥重建](04-cache-breakdown-mutex.md)、[延迟双删](07-delayed-double-delete.md)。官方来源：[Redis TTL](https://redis.io/docs/latest/commands/ttl/)、[Redis SET 的覆盖和过期语义](https://redis.io/docs/latest/commands/set/)。
