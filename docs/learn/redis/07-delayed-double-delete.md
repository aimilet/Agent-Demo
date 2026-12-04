# 延迟双删：工单统计的提交后失效

更新日期：2026-11-03。代码入口：[TicketServiceImpl.afterTicketMutation](../../../src/main/java/com/fancy/taxiagent/service/impl/TicketServiceImpl.java) 与 [DelayedCacheEvictor](../../../src/main/java/com/fancy/taxiagent/service/base/DelayedCacheEvictor.java)。

## 一、当前为什么要删缓存

工单创建、取消、评价、认领、转交、处理、回复、升级和用户补充会改变统计或列表内容。实际写入成功后统一调用 `afterTicketMutation(ticketId, previousStatus)`，不能将旧版“所有写方法都没有失效”的描述当当前事实。

统计缓存按天保存一个 JSON，TTL 为二十至三十秒。失效能让后续查询尽早看到已提交工单；短 TTL 不代替写入收尾。

## 二、统一收尾的顺序

```java
private void afterTicketMutation(String ticketId, Integer previousStatus) {
    Ticket current = getTicketByTicketId(ticketId);
    TicketPoolIndex.Change change = ticketPoolIndex.prepare(previousStatus, current);
    evictTicketStatistics();
    afterCommit(() -> ticketPoolIndex.synchronize(change));
}
```

`prepare` 在当前业务事务保存受影响状态版本，捕获不可变的新状态。`evictTicketStatistics` 注册提交回调：先删除当天统计 key，再安排五百毫秒后第二次删除。索引同步是另一提交回调，不能把 Redis 写入拉进 MySQL 的回滚范围。

## 三、一次删除为什么不够

```text
R：缓存 miss → 查到旧统计 ─────────────────────→ 回填旧统计
W：                    工单提交 → 第一次 DEL → 等待 → 第二次 DEL
```

重建锁只限制读方并发，不锁住业务写方。R 可以在 W 提交前读到旧值、在第一次删除之后回填。第二次删除针对这类迟到旧回填。

删除要在提交后执行。若在事务未提交时删除，其他读方可能查到旧数据库快照并回填，事务还可能回滚，无法据此代表新事实。

## 四、它的保证范围

双删能减少部分旧值停留窗口，不保证任意慢请求下强一致。读方晚于第二次删除回填时仍会短时陈旧；延迟调度是进程内任务，进程退出或缓存故障可能导致未执行。

提交回调失败只记录事件，不把已经提交的工单创建或状态操作改成失败响应。工单索引另以 SQL 版本失配发现漏同步，统计依赖读取重建和短 TTL；两条恢复机制不能混为一谈。

## 五、为什么保留统一方法

统一入口便于核对每个成功写分支都有版本、失效和索引收尾。AOP 也能实现这些动作，但必须处理事务提交时机、实际更新是否成功，以及类内调用绕过代理。

不能把 `@AfterReturning` 等同于事务已经提交，也不能声称注解只能表达缓存删除。本项目沿用统一方法，没有增加依赖或通用缓存切面。

## 六、验证与后续边界

离线业务回归覆盖事务回滚、提交后缓存异常和工单索引版本。数据库、Redis 与延迟组件使用替身，尚未对真实慢读、进程退出或压力下的陈旧时间进行测量。

统计每天一个数据 key，随机 TTL 不构成多 key 雪崩治理证据。真实需求若要求更严格的陈旧上界，应另评估可靠失效、版本化统计或受控重建，不用固定五百毫秒作强一致性证明。

相关内容：[统计互斥重建](04-cache-breakdown-mutex.md)、[城市墓碑](08-city-code-tombstone.md)、[工单完整索引](23-ticket-pool-zset.md)、[业务验收](../../business-consistency.md#验证与边界)。官方来源：[Spring 事务同步](https://docs.spring.io/spring-framework/docs/current/javadoc-api/org/springframework/transaction/support/TransactionSynchronization.html)、[Redis SET](https://redis.io/docs/latest/commands/set/)。
