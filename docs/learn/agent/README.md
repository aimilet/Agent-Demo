# Agent 学习笔记

本目录用于整理本项目 AI Agent 层（`src/main/java/com/fancy/taxiagent/agentbase/`、`agents/`）的学习笔记，与 `../redis/` 平行。

## 已有笔记

| 笔记 | 内容 |
| --- | --- |
| [ReAct 工具循环的停止、纠偏与恢复](01-react-execution-control.md) | pi、Codex、DeepSeek Harness 与 OpenHands 的源码对比，以及 TaxiAgent 的执行控制建议和误判场景 |
| [多实例会话并发：执行权、邮箱与版本校验](02-session-concurrency.md) | 锁的性能边界、按会话单执行者与异步排队，以及乐观锁和故障接管的适用范围 |
| [会话邮箱实现与验证](../../chat-mailbox.md) | MySQL 可靠请求、执行代次、可重连事件、取消和确认版本，以及未知工具结果的隔离边界 |
| [同会话多意图：任务隔离与 Agent 协作](03-task-routing-and-collaboration.md) | 每轮路由、任务历史与确认隔离，LangGraph、OpenAI Agents SDK 和 Spring AI Alibaba 的编排参照，第一阶段实现及第二阶段边界 |
| [第二阶段：复合任务协作与下单幂等](04-bounded-coordination-and-order-idempotency.md) | 有界依赖计划、只读专家并行、父子生命周期与共享额度，以及稳定下单键、事务和可恢复发布 |

## 相关代码入口

| 主题 | 代码落点 |
|---|---|
| 四类 Agent 的职责划分与路由 | `agents/DailyAgent`、`OrderAgent`、`SupportAgent`、`FallbackAgent` |
| 会话执行调度与持久化运行 | `service/base/ChatMailbox`、`agentbase/execution/AgentRun`、`MySqlChatMailboxStore` |
| 复合协调与底层下单幂等 | `service/base/TaskCoordinator`、`agentbase/execution/TaskAgentRun`、`service/base/OrderCreationStore` |
| 工具调用（Function Calling）注册与回调 | `agentbase/tool/` |
| 记忆系统的分层存储 | `agentbase/memory/`（Heap / Redis / MySQL / ES） |
| 消息解析与 Advisor 机制 | `agentbase/memory/MessageParser`、`MemoryAdvisor` |
| RAG 检索 | `agentbase/rag/` |
| 外部 API 接入（高德 / 和风天气） | `agentbase/amap/`、`agentbase/qweather/` |
