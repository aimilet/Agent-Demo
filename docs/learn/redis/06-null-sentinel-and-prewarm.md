# 空值哨兵、冷回填与权威状态

缓存 key 缺失表示需要核对数据，哨兵表示查询时得到的已知空结果。它们都是有期限的加速信息，业务约束仍由权威数据库决定。

| 数据 | 哨兵 / 值 | TTL |
| --- | --- | --- |
| 订单不存在 | __MISSING__ | 60 秒 |
| 订单状态 | 状态码 | 2 小时 |
| 司机临时占用 | __IDLE__ 或订单号 | 6 小时 |
| 城市编码空结果 | __NULL__ | 7 天 |

[OrderGrabService](../../../src/main/java/com/fancy/taxiagent/service/base/OrderGrabService.java) 的订单状态从订单主键读取，司机状态从 [DriverOrderStore](../../../src/main/java/com/fancy/taxiagent/service/base/DriverOrderStore.java) 的占用主键读取。冷回填用 SET NX，防止旧空结果覆盖回源期间产生的新预占；回滚和终态释放用原子比较更新。

普通 GET 不会自动延长 TTL。哨兵也不能授予一司机多单，接单必须在数据库事务中成功占用司机行。提交结果未知时先核对权威状态，不能把未确认的提交当成失败直接释放。

城市编码继续使用原 CityCodeUtil 缓存和墓碑机制，其在途回填与主动失效边界见 [城市编码文档](08-city-code-tombstone.md)。订单与工单的当前一致性修复见 [业务一致性](../../business-consistency.md)。
