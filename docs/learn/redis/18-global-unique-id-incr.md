# 业务编号、号段分配与创建幂等

更新日期：2026-11-03。工单编号入口为 [TicketServiceImpl.generateTicketId](../../../src/main/java/com/fancy/taxiagent/service/impl/TicketServiceImpl.java)，订单编号入口为 [OrderIdAllocator](../../../src/main/java/com/fancy/taxiagent/service/base/OrderIdAllocator.java)。

## 一、两类编号的当前实现

| 对象 | 分配方式 | 含义 |
| --- | --- | --- |
| 订单 orderId | MySQL 号段 | 数据库协调分配，实例在领取段内发号 |
| 工单 ticketId | Redis INCR 日序列 | T + yyyyMMdd + 类型码 + 至少五位序号 |
| 工单主键 id | 数据库实体主键 | 列表排序和内部索引身份 |
| 创建稳定键 | 独立幂等表 | 识别同一业务动作的重试 |

主键、业务号与幂等键不能混为一谈。每次重试生成不同且唯一的 ID，仍可能创建两份业务。

## 二、工单编号流程

```text
应用日期 → ticket:no:<yyyyMMdd> → INCR
                                 ↓
                         seq==1 时设置两天 TTL
                                 ↓
                 T + 日期 + 类型 + %05d 序号
```

计数器跨类型共享，类型码进入业务号。%05d 表示最少五位，不会把超过五位的数字截断；实际业务号字段和创建结果仍有长度限制。

key 目前由 TicketServiceImpl 内部组合，不在 RedisKeyConstants 中。INCR 是单次原子分配，首次 EXPIRE 是另一条命令；两步之间失败可能留下不带 TTL 的计数器。

## 三、失败与恢复边界

Redis 序号分配不参与 MySQL 回滚，事务失败会留下序号空洞，不能通过退回计数器修补。唯一键防止重复业务号落库，不保证 Redis 故障后发号过程永不失败。

Redis 重启或计数器丢失可能重用历史序号；数据库会拒绝冲突，当前没有完整的序列对账与自动恢复。多实例还需统一日期口径，业务号的日期排序不代表全局严格提交顺序。

订单已采用 MySQL 号段，不能继续声称订单用旧固定机器号或毫秒随机后缀。其他雪花调用如 FAQ ID 仍需独立核对唯一域与机器号。

## 四、创建幂等解决的是另一问题

工单用户与稳定键共同唯一，参数指纹不同拒绝复用；工单、首条消息、结果与状态版本共同提交。重试复用原 key，已经创建则返回原工单号，不再次分配序号。

HTTP 使用 Idempotency-Key；Agent 工单使用请求、任务与参数生成的指纹键。订单 Agent 使用 task_ 加任务 ID，订单、结果、首次超时与 outbox 同事务保存。

幂等表可以防同动作重复创建，不能恢复丢失的 Redis 日序列。编号恢复、记录保留和其他动作幂等仍是独立维护项。

## 五、验证与导航

当前业务回归覆盖同键同参、同键异参、事务回滚和未知提交后的核对，数据库/Redis 为替身。未执行真实序列丢失实验或吞吐测试。

相关说明：[订单创建](../../../src/main/resources/api/order-creation.md)、[工单协议](../../../src/main/resources/api/business-consistency.md)、[业务验收](../../business-consistency.md#验证与边界)。官方来源：[Redis INCR](https://redis.io/docs/latest/commands/incr/)、[Redis EXPIRE](https://redis.io/docs/latest/commands/expire/)。
