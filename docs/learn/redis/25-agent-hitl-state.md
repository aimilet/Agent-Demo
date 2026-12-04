# Agent 的 HITL：任务确认、持久化与恢复

更新日期：2026-11-03。源码基线 `178fa40`。当前确认状态由 MySQL 任务和可靠邮箱保存，旧会话 Hash 的 break 标记已不承担新订单恢复与授权。

## 一、为什么需要独立确认状态

下单前用户要核对起终点、车型、预约时间和价格。模型输出不能代替用户同意，也不能把等待用户的状态只保存在当前 Java 调用栈里。

`sys_chat_task` 保存订单草稿、报价、待确认调用与版本；邮箱保存请求、执行者代次、事件及可重连结果。HTTP 响应结束、逻辑任务等待和后台运行真正退出是三个不同状态。

## 二、当前调用链

```text
POST /chat/v2/c/{id}
  → 请求认证与会话归属 → 邮箱入队 → 领取执行权 → 每轮任务路由
  → OrderAgent → 参数、路线和报价 → notifyUser
  → 保存待确认状态、检查点与事件 → 返回 taskId、confirmationId
  → 本请求 WAITING_CONFIRMATION，订单任务继续存在

POST /chat/v2/r/{id}
  → 新 requestId + 原 taskId + 最新 confirmationId + 明确反馈
  → 入队、领取、反馈事务验证
  → 保存反馈原文与工具响应，消费当前确认
  → 当前草稿获得授权后继续创建，或接续修改并使旧报价失效
```

`notifyUser` 可以请求展示当前报价，服务端仍核对报价完整性与执行权。待确认状态先持久化，客户端确认事件才有可恢复的事实依据。

## 三、恢复的是什么

恢复重新读取任务状态和历史工具调用组，把反馈配对为真实 `notifyUser` 响应，再启动受预算约束的模型执行。它不恢复旧线程或 Java 调用栈，也不让客户端直接指定任意工具结果。

反馈、工具原文、历史关联与确认消费在同一短事务中保存。请求中断而反馈尚未消费时保留待确认任务；旧确认、旧执行者或旧历史版本不能继续授权。

`markOrderReadyForCreate` 和 `createOrder` 都要求 approvedRevision 与 draftRevision 相同。修改参数或报价后必须重新核对，摘要、偏好、意图标签和普通“好的”不能获得授权。

## 四、等待期间可以切换任务

待确认订单不占有整个会话的意图路由。用户询问天气、规则或已有订单时，绑定相应查询任务，读取该任务历史及允许共享的订单事实；查询结束不清除订单确认。

查看或继续待确认草稿可以再次展示当前报价。创建成功只结束该订单任务，聊天保留真实订单引用，可以查询详情或建立下一笔订单任务。

## 五、重连、取消与未知结果

| 动作 | 行为 |
| --- | --- |
| 浏览器断连 | 取消事件观察，已接受的工作继续执行并保存结果 |
| GET 事件重连 | 按 requestId 与完整游标读取持久化事件，不再次调用模型 |
| 显式停止请求 | 取消模型订阅并阻止后续工具派发 |
| 停止尚未返回的写工具 | 不撤销已派发操作，保留运行槽直到真实退出或隔离处理 |
| 确认重复/过期 | 按确认身份与版本拒绝，不再次授权 |
| 创建结果未知 | 核对原稳定键和业务引用，不换新身份盲目创建 |

Agent 下单的稳定创建键是 `task_ + taskId`。业务订单、幂等结果、首次超时待办、outbox 与任务创建事实通过最终事务协调。取消订阅不承诺强制终止底层阻塞 I/O。

## 六、源码与验证

入口见 [ChatController](../../../src/main/java/com/fancy/taxiagent/controller/ChatController.java)、[OrderAgent](../../../src/main/java/com/fancy/taxiagent/agents/OrderAgent.java)、[ChatTaskStore](../../../src/main/java/com/fancy/taxiagent/agentbase/task/ChatTaskStore.java) 和 [OrderTool](../../../src/main/java/com/fancy/taxiagent/agentbase/tool/OrderTool.java)。

离线回归覆盖未确认创建、普通“好的”、报价变更、重复反馈、工具配对、未知提交、缓存失败和同会话任务切换。真实模型与业务环境尚未联调，不能用替身测试推导指代质量或线上成功率。

协议见 [对话事件接口](../../../src/main/resources/api/chat-v2.md)，边界见 [会话邮箱](../../chat-mailbox.md)、[多阶段门禁](11-two-phase-confirm-token.md) 和 [业务验收](../../business-consistency.md)。
