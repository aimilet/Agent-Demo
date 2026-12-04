# 司机抢单：Lua 预检与数据库一司机一单

更新日期：2026-11-03，源码基线 `178fa40`。代码入口按方法定位，旧行号不再作为当前引用。

司机抢单采用秒杀式预检：先读取订单状态和司机临时占用，Lua 把校验与预占放在同一次 Redis 执行中。数据库条件更新决定订单归属，司机占用表决定同一司机能否接下一笔未结束订单。

## 数据流

```text
认证司机 -> 尝试订单锁（不等待） -> Redis 预检与司机预占
                                    |
                                    v
               订单行锁 -> 条件占用司机行 -> 更新订单 -> 保存到达检查
                                    |
                              同一事务提交
                                    |
                          同步缓存与地理索引
```

[OrderGrabService](../../../src/main/java/com/fancy/taxiagent/service/base/OrderGrabService.java) 的冷回填使用 NX。旧请求查到空闲后不能无条件覆盖另一请求的司机预占。回滚和释放使用 SET_STRING_IF_MATCH，在一个 Lua 内比较期望订单再写新值。

Lua 原子性只覆盖脚本内部。缓存丢失或回填窗口仍可能让预检失准，因此 [DriverOrderStore](../../../src/main/java/com/fancy/taxiagent/service/base/DriverOrderStore.java) 在 MySQL 保存 driver_id 唯一占用行。占用、订单接单和超时检查共用事务；任一写入失败全部回滚。

结束行程、取消和到达超时回池同事务释放匹配订单。未知提交先核对权威占用，不能盲目释放。缓存中的空闲状态只用于加速，不能单独证明司机有创建第二笔订单的权限。

订单状态缓存为两小时，不存在哨兵为六十秒，司机临时位为六小时。提交后释放缓存失败时，后续忙状态会通过占用主键核对；数据库仍拒绝重复占用。

## 数据库约束与失败路径

`sys_driver_order_slot` 以 driver_id 为主键，order_id 唯一且可空。接单事务先锁订单，再执行司机占用条件更新，最后更新仍为 CREATED 且 driver_id 为空的订单并保存到达待办。关键占用 SQL：

```sql
UPDATE sys_driver_order_slot
SET order_id = ?
WHERE driver_id = ? AND order_id IS NULL;
```

受影响行数不为 1 时拒绝接单，外层事务回滚。不同订单的司机竞争在同一占用行汇合；同一订单的不同司机竞争仍受订单行锁与状态条件限制。

| 情况 | 当前处理 |
| --- | --- |
| 热点订单锁已被持有 | 立即返回业务冲突，不先占司机 |
| 到达待办保存失败 | 订单和司机占用一起回滚 |
| 数据库提交结果未知 | 查权威占用并原子修正匹配预占，无法核对不盲目释放 |
| 提交后缓存或解锁失败 | 记录事件，保留已提交业务结果 |
| 旧订单迟到释放 | SQL 和 Lua 都按匹配订单操作，不清除另一笔占用 |

## 可用性与验证边界

入口仍依赖 Redis 和 Redisson，没有完整的数据库抢单降级入口。订单状态与司机临时位采用不同 ID 的 key，当前未证明 Redis Cluster 同槽分区。数据库约束保障业务不变量，不能据此声称已经验证故障下可用性或吞吐提升。

`BusinessOrderTest` 覆盖同司机双订单、待办回滚、未知提交、缓存和解锁失败、终态释放；Java 的数据库及 Redis 使用替身。`BusinessMysqlTest` 提供可选隔离库验证，当前跳过。

升级前必须检查已有司机多单，迁移不会随机保留一笔。实现、协议和验证见 [业务一致性修复](../../business-consistency.md)。资料来源：[Redis 脚本原子性](https://redis.io/docs/latest/develop/programmability/eval-intro/)、[MySQL 条件更新与行锁](https://dev.mysql.com/doc/refman/8.4/en/innodb-locking-reads.html)。
