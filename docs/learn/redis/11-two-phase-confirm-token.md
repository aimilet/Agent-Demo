# 工具流程门禁、用户确认与业务幂等

更新日期：2026-11-03。当前新订单状态来自 [ChatTaskStore](../../../src/main/java/com/fancy/taxiagent/agentbase/task/ChatTaskStore.java)，工具入口位于 [OrderTool](../../../src/main/java/com/fancy/taxiagent/agentbase/tool/OrderTool.java) 和 [OrderSearchTool](../../../src/main/java/com/fancy/taxiagent/agentbase/tool/OrderSearchTool.java)。

## 一、三种约束不能混为一谈

| 约束 | 回答的问题 | 当前实现 |
| --- | --- | --- |
| 流程门禁 | 参数、路线和报价是否准备好 | 订单任务字段中的准备状态 |
| 用户确认 | 用户是否明确同意当前报价 | 持久化确认 ID、草稿版本与 approvedRevision |
| 业务幂等 | 同一创建动作是否已完成 | MySQL 稳定键、参数指纹与业务结果 |

有 ReadyForCreate 字段不意味着用户已授权，有唯一订单 ID 也不意味着重试不会多建订单。模型可以请求展示报价，不能自行生成有效用户确认。

## 二、新订单的当前数据流

```text
任务槽位 → 参数检查 → 地图与算价 → 当前报价
                                      ↓
                           保存待确认调用与确认 ID
                                      ↓
                          用户明确反馈 + 最新确认 ID
                                      ↓
                 反馈、工具配对、原文与确认消费同事务
                                      ↓
                    approvedRevision == draftRevision
                                      ↓
                      创建准备 → 业务与任务共同提交
```

`OrderTool` 按 taskId 读写权威草稿，Redis 只缓存匹配版本。`ReadyforRoute`、`ReadyforConfirm`、`ReadyForCreate` 是工具流程字段，不能再描述为会话 Hash 中独立的一次性创建凭据。

`markOrderReadyForCreate` 在写准备状态前检查 approvedRevision 与 draftRevision；`createOrder` 再次检查这两个版本及准备状态。参数或报价变化使旧确认和授权失效，必须重新算价和确认。

等待用户期间可以切换天气、规则或订单查询任务。专家仅获得本任务历史与有来源的共享事实，另一任务的确认不会授权当前订单。

## 三、确认消费与重复请求

确认反馈携带 taskId、confirmationId 和新的 requestId。入队、领取及反馈事务分别检查归属与有效性；保存反馈和消费确认一起提交，避免先删标记再因历史写入失败丢失恢复状态。

同一个可靠请求可用原 requestId 查询或重连结果。重复旧确认无法重复授权；业务创建还使用 `task_ + taskId`，同一订单任务始终核对同一结果。新建另一笔订单需要另一任务。

“好的”、意图标签、摘要和偏好都不是创建授权。`notifyUser` 的合法报价和执行权须在保存确认时通过服务端核对。

## 四、取消检查仍有独立边界

`OrderSearchTool.verifyCancelConditions` 查询本人订单，计算当前取消提示，写入会话 Hash 的 `readyForCancel` 和可选 `cancelFee`。`cancelOrder` 检查该标记，再调用订单服务。

订单服务现已从真实用户角色检查归属与当前状态，并在数据库事务内取消和释放匹配司机。这修复对象授权与状态一致性，不等于取消检查标记已经变成可信报价凭据：

- 标记没有完整绑定订单 ID、费用快照和版本。
- hasKey 与删除不是完整的一次性消费协议。
- 费用检查和实际取消之间可能跨过时间阈值。

因此不能用 A 单检查结果解释成对 B 单的费用确认，也不能将缓存提示当实际账单。取消确认快照仍需独立业务设计，本次未扩展。

## 五、HTTP 与 Agent 的幂等身份

| 创建动作 | 身份 |
| --- | --- |
| HTTP 订单 | 必填 Idempotency-Key，经服务端构造 api_ 键 |
| Agent 订单 | task_ 加订单任务 ID |
| HTTP 工单 | 必填 Idempotency-Key，经服务端构造 api_ 键 |
| Agent 工单 | 当前请求、任务与规范化参数的 agent_ 指纹键 |

身份由服务端构造，用户与键共同隔离。同键同参复用结果，同键异参拒绝。工具 callId 只用于消息关联，不承担这份业务去重职责。

## 六、验证与剩余工作

现有任务回归覆盖普通“好的”不授权、修改后旧报价失效、同会话第二笔订单隔离、跨任务原文拒绝、确认消费回滚和未知提交。订单/工单回归覆盖重复创建与事务结果；测试数据库及模型为替身。

完整确认协议见 [会话邮箱](../../chat-mailbox.md) 和 [任务路由](../agent/03-task-routing-and-collaboration.md)。接口与幂等说明见 [业务协议](../../../src/main/resources/api/business-consistency.md) 和 [订单创建](../../../src/main/resources/api/order-creation.md)。真实模型指代质量、取消费用确认与其他业务动作的请求幂等仍待完善。
