# 分布式锁与数据库业务约束

订单状态流转使用 Redisson 订单级锁，缓存重建使用已有 RedisLock。锁减少重复工作；订单归属、司机占用与超时执行权由数据库短事务决定。

## 订单锁

[RideOrderServiceImpl](../../../src/main/java/com/fancy/taxiagent/service/impl/RideOrderServiceImpl.java) 的普通订单动作最多等待三秒，抢单入口使用零等待，热点失败请求立即获得业务冲突。调用 tryLock(wait, TimeUnit.SECONDS)，使用 Redisson 看门狗续租；不再依赖固定十秒租约覆盖所有 I/O。

状态更新在 [DriverOrderStore](../../../src/main/java/com/fancy/taxiagent/service/base/DriverOrderStore.java) 的事务中锁定当前订单行，再修改司机占用与任务。缓存收尾放在提交后，锁释放前执行；即使锁失效，条件更新和唯一占用行仍保护数据库事实。

## 缓存重建锁

[RedisLock](../../../src/main/java/com/fancy/taxiagent/service/base/RedisLock.java) 使用 SET NX 加过期时间，解锁通过 Lua 比较令牌再删除。它不可重入、不会自动续期。重建锁过期可能造成重复构建，因此工单索引还要用数据库版本和临时集合完整性检查保护发布。

普通 GET 不会续租。看门狗也不能替代数据库约束或外部操作幂等。实际等待时间和吞吐仍需使用真实数据库、Redis 及业务请求压测。

完整改动、迁移与回归见 [业务一致性修复](../../business-consistency.md)。资料来源：[Redisson 锁与租约](https://redisson.pro/docs/data-and-services/locks-and-synchronizers/)、[MySQL 锁定读](https://dev.mysql.com/doc/refman/8.4/en/innodb-locking-reads.html)。
