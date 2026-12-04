# 可靠订单超时待办

更新日期：2026-11-03，源码基线 `178fa40`。旧 Redis ZSet 排期已移除，当前组件使用 MySQL。

当前订单超时待办使用 MySQL 保存截止、代次、owner 和租约。[OrderDelayQueue](../../../src/main/java/com/fancy/taxiagent/service/base/OrderDelayQueue.java) 保留组件入口，领取不删除任务，只有完成后才确认，失败或进程退出可以恢复。

## 状态与截止

| 订单状态 | 默认时长 | 到期动作 |
| --- | --- | --- |
| CREATED | 15 分钟 | 系统取消 |
| DRIVER_ACCEPTED | 10 分钟 | 释放司机并回到待接单池 |
| FINISHED_WAIT_PAY | 30 分钟 | 保留账单并系统关单 |

创建、接单、回池和结束行程保存截止；到达、支付、取消撤销对应待办。改期与业务状态、司机占用一起提交，截止基于状态锚点时间，失败重试不延长业务期限。

## 领取与确认

[OrderTimeoutJob](../../../src/main/java/com/fancy/taxiagent/service/base/OrderTimeoutJob.java) 默认每五秒最多领取一百项。领取使用 FOR UPDATE SKIP LOCKED，租约一百二十秒，并递增 generation。业务处理在订单行锁事务内再次核对任务 owner、代次和有效租约。

成功只确认当前领取；改期后旧确认不删除新检查。处理失败保留任务，五秒后重试；保存重试失败仍可在租约到期后接管。重复检查会重读当前状态和锚点，不重放过期的业务判断。

单纯 ZREM 的返回值可以裁决谁删除了一个 Redis 成员，却不能证明随后业务已完成。可靠消费需要持久化待办、执行权、结果提交与确认；本实现把这些职责交给已有 MySQL 事务。Redis 故障不删除权威超时任务。

## 执行权与提交边界

领取事务只锁待办表并保存 owner、递增代次和租约，结束后才开始业务。业务事务先锁订单，再锁任务并核对 owner、generation 与数据库时间下的有效租约；相同锁顺序用于状态变更和改期，失权工作不能推进订单。

成功确认按订单、代次、owner 和有效租约删除。业务转终态可能已在同一事务撤销待办，此时 ACK 零行是正常结果。改期或新实例接管后，旧 ACK 和旧重试不匹配新代次。

| 故障窗口 | 恢复方式 |
| --- | --- |
| 创建事务失败 | 订单、幂等结果、首次待办和 outbox 一起回滚 |
| 领取后进程退出 | 保留任务，租约到期后接管 |
| 业务事务失败 | 回滚状态和释放，保存本代次重试 |
| 重试记录保存失败 | 原租约到期后仍可领取 |
| 订单已删除 | 只确认清理本次有效领取 |

## 时效与容量

五秒是轮询间隔，不是处理时延承诺。当前批次领取后顺序处理，积压、慢任务和底层 I/O 会推迟后续项；批量租约、批次大小与实际耗时需一起测量。多实例可用 SKIP LOCKED 分摊领取，但不承诺公平分配或 exactly-once。

租约以数据库时间判断，业务截止按状态锚点和应用时区换算。多实例应使用一致时钟与时区。SKIP LOCKED 适合队列表领取，不应直接用于需要完整结果的普通业务查询。

`BusinessTimeoutTest` 覆盖崩溃后接管、旧领取失权、改期后的旧确认及失败重试；真实 SQL 锁测试当前跳过，未进行真实吞吐或积压时效测量。

已有数据库迁移会为活跃订单建立一次立即核对，工作器按实际配置重算。部署和验证见 [业务一致性修复](../../business-consistency.md)。实际任务时效仍依赖数据库、业务处理时间和扫描容量，当前没有真实吞吐测量。

资料来源：[MySQL 锁定读与 SKIP LOCKED](https://dev.mysql.com/doc/refman/8.4/en/innodb-locking-reads.html)、[Spring TransactionTemplate](https://docs.spring.io/spring-framework/reference/data-access/transaction/programmatic.html)。
