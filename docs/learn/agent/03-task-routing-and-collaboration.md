# 同会话多意图：任务隔离与 Agent 协作

推荐在同一会话中按每轮意图选择专家，并将未完成任务独立保存；在这个基础上，再支持同一请求调用多个专家。历史按任务组装，意图作为检索和路由信息。第一阶段保留现有四类 Agent 和可靠邮箱，不新增框架依赖。

核对日期：2026-11-03。设计基线：`f487d34`，分支 `feat/context-memory`。本文保留第一阶段每轮路由、任务状态、确认与历史隔离的设计背景；第二阶段复合请求、只读专家并行与底层幂等已实现，当前协议与边界见 [第二阶段](04-bounded-coordination-and-order-idempotency.md)。

## 当前限制与改动边界

| 改造前机制 | 原限制 | 第一阶段实现 |
| --- | --- | --- |
| `ChatServiceImpl.chat()` 在已有 `classification=ORDER` 时仍转给 Order | 新消息即使分类为天气或规则，也不能切换专家 | 每轮重新识别意图并绑定任务；旧路由结果不作为会话所有权 |
| `ChatServiceImpl` 检查会话锁，`OrderTool.createOrder()` 关闭整个会话 | 下单完成后不能在原会话询问订单或其他内容 | 完成下单任务，保留聊天；会话关闭保留独立业务含义 |
| 邮箱会话行保存单个 `confirmation_id`，入队与领取均调用 `checkConfirmation()` | 等待确认时，其他普通消息缺少确认 ID 会被拒绝；带 ID 又被视为订单反馈 | 确认版本属于订单任务，只在确认或修改该任务时检查和消费 |
| 订单槽位、算价状态和创建标记通过 `chatInfoKey(chatId)` 保存 | 一个聊天承载一份订单草稿，不能安全区分不同订单任务 | 槽位、报价、确认和创建状态按 `taskId` 保存 |
| `ContextBuilder` 的历史与摘要按 `chatId` 读取 | 专家共享整段历史；全局待确认调用也会阻止其他模型请求通过配对校验 | 保留会话日志，另按任务构建专家历史及摘要 |
| Agent 接收 `AgentRun`，自己发出请求完成信号 | 直接把现有 Agent 包成子工具会提前结束父请求 | 第一阶段保持单专家；第二阶段区分子任务结果与父请求结束 |

源码入口：[路由](../../../src/main/java/com/fancy/taxiagent/service/impl/ChatServiceImpl.java)、[订单工具](../../../src/main/java/com/fancy/taxiagent/agentbase/tool/OrderTool.java)、[确认校验](../../../src/main/java/com/fancy/taxiagent/agentbase/execution/MySqlChatMailboxStore.java)、[上下文](../../../src/main/java/com/fancy/taxiagent/agentbase/memory/ContextBuilder.java)、[调用配对](../../../src/main/java/com/fancy/taxiagent/agentbase/memory/HistoryTurns.java)。第一阶段同时调整了路由、任务状态、确认协议与上下文边界。

## 标签、任务与上下文

| 标识 | 回答的问题 | 例子 |
| --- | --- | --- |
| `chatId` | 用户正在使用哪个聊天界面 | 同一个出租车会话 |
| `requestId` | 本次输入是否已经接受或执行 | 防止重试重复执行，关联 SSE |
| `intent` | 本轮需要哪类能力 | 创建订单、询问天气、查询规则、查询订单 |
| `taskId` | 正在处理或引用哪个具体任务 | 去北京南站的订单草稿，而非该聊天中的所有订单 |
| `confirmationId` / 任务版本 | 用户正在确认哪份具体报价 | 参数修改后旧报价不能再次消费 |

“只给对应意图的历史”可以减少噪声，但还需要任务标识与显式共享事实：

- “去北京南站，那里会下雨吗？”的地点来自订单任务；天气 Agent 需要这项事实。
- 同一聊天先后创建两笔订单，都属于 ORDER；按标签读取会混合两个任务的起终点和确认。
- “好的”紧跟天气回答时，可能只是在确认收到信息，不能因为还有一笔待确认订单就视为下单授权。
- 一条输入可以包含修改订单和询问规则；原始用户消息保留一次，允许关联多个任务，子问题不能改写原始授权。

普通文本由后端识别意图。前端可提供 `intentHint` 或选择 `taskId`，作为路由提示；服务端仍验证类型、归属与允许操作。确认继续携带绑定实际任务与报价版本的确认 ID，意图标签不授予写权限。无法明确指向任务的短句先澄清，不自动选择另一笔订单。

## 开源方案提供了什么

| 方案 | 已核对的机制 | 本项目可以采用的部分 |
| --- | --- | --- |
| [LangChain / LangGraph Subagents](https://docs.langchain.com/oss/python/langchain/multi-agent/subagents) | 主协调者调用专家工具，输入和返回结果可定制；默认子调用不保留自身对话记忆 | 在委派边界构建任务上下文，返回有明确来源的结果 |
| [LangGraph Router](https://docs.langchain.com/oss/python/langchain/multi-agent/router) | 分类可选择一个或多个专家；多轮路由需要自行管理历史 | 单意图直接分发，复合查询拆分与汇总 |
| [LangGraph Handoffs](https://docs.langchain.com/oss/python/langchain/multi-agent/handoffs) | 状态驱动专家切换；传递消息时仍须保留工具调用与响应配对 | 用明确状态控制补参数、算价和确认阶段 |
| [OpenAI 官方文档：Agents SDK 编排](https://developers.openai.com/api/docs/guides/agents/orchestration) | Handoff 移交回复控制权；agents-as-tools 由主 Agent 保留回复控制 | 复杂请求由协调者统一收口，专家完成有界子任务 |
| [Spring AI Alibaba Supervisor 示例](https://github.com/alibaba/spring-ai-alibaba/blob/17e26ff6fe951d605771c1845229ca3edb043634/examples/multiagent-patterns/supervisor/README.md) | 通过 `AgentTool` 委派专家，示例只传任务输入，业务 API 使用替身 | 与现有 Java 技术栈一致的专家委派机制 |
| [Spring AI Alibaba Handoffs 示例](https://github.com/alibaba/spring-ai-alibaba/blob/main/examples/multiagent-patterns/handoffs-multiagent/README.md) | 根据 `active_agent` 在图节点间切换；示例传递完整历史 | 借鉴控制流，按本项目的任务边界重新设计历史传递 |

这些编排机制仍需应用定义任务状态、权限与消息归属。OpenAI 官方文档还明确区分 [运行时上下文与模型上下文](https://developers.openai.com/api/docs/guides/agents/define-agents)：用户身份、存储客户端和执行控制留在代码侧，模型仅看到当前工作所需的数据。

本地 POM 与 JAR 已核对：`spring-ai-alibaba-agent-framework:1.1.0.0-RC2` 包含 `SupervisorAgent`、`LlmRoutingAgent`、`ParallelAgent` 和 `AgentTool`。该版本的 `AgentTool.getFunctionToolCallback()` 接受 `ReactAgent`；当前业务 Agent 是带手动循环的 Spring 服务，不能直接代入此 API。

另核对了 [AgentTool 源码](https://github.com/alibaba/spring-ai-alibaba/blob/17e26ff6fe951d605771c1845229ca3edb043634/spring-ai-alibaba-agent-framework/src/main/java/com/alibaba/cloud/ai/graph/agent/AgentTool.java)：子调用配置的线程标识由父线程与 Agent 名称派生。使用持久化时仍须明确任务命名空间，不能假设 Agent 名称能区分同一聊天内的两笔订单。该源码快照用于机制分析，未在本项目运行示例。

## 推荐架构

```mermaid
flowchart TD
    U[用户当前消息] --> M[现有可靠邮箱]
    M --> C[会话协调器：每轮识别意图与任务引用]
    C --> T[任务索引与状态：taskId / 参数 / 版本 / 确认]
    T --> B[任务上下文组装]
    B --> O[OrderAgent]
    B --> D[DailyAgent]
    B --> S[SupportAgent：订单查询 / 规则 / 售后]
    B --> F[FallbackAgent]
    O --> R[保存任务事实与结果]
    D --> R
    S --> R
    F --> R
    R --> V[同一聊天内显示回复与任务状态]
```

协调器先用应用代码维护任务索引和执行边界，复用现有分类能力。单意图请求直接使用领域 Agent 的结果，不为每轮额外增加一个模型汇总调用。规则和订单查询已有 Support 工具，第一阶段继续复用，按本轮用途约束允许工具。

四类 Agent 已是 Spring 服务，可以按需调用；“待命”不需要四条永久工作线程或四个一直运行的模型循环。任务状态存储在持久化层，请求上下文独立创建，不放在 Agent 单例字段中。

专家的模型输入由以下信息组成：

```text
本专家的指令与允许工具
+ 当前用户原话，以及本专家需要处理的子问题
+ 当前任务的近期原文、任务摘要及完整工具调用组
+ 当前任务的实时业务状态
+ 明确共享的只读事实及来源引用
+ 已有用户偏好、时间和本次需要的位置数据
```

共享事实可以包括目的地坐标、已创建的订单 ID、当前报价和来源版本。创建权限、确认消费标记与执行所有者留在权威代码侧；其他 Agent 的判断或摘要不能修改它们。订单查询和规则问题重新调用实际只读工具，历史摘要不代表实时订单状态。

完整用户/助手日志继续按 `chatId` 保存，用于界面展示和审计；专家视图通过任务关联读取。工具调用与结果按完整组关联，摘要按任务保存覆盖游标，工具原文回查验证任务归属。全局待确认调用留在订单任务中，不传给天气或规则 Agent，也不伪造“用户同意”来补齐全局历史。

## 一段应当支持的对话

| 用户输入 | 本轮处理者 | 下单任务变化 |
| --- | --- | --- |
| 帮我叫车去北京南站 | Order | 建立 O1，补参数、算价并形成确认 C1 |
| 那里天气怎样 | Daily | 只读共享 O1 的目的地；O1 与 C1 保留 |
| 专车能带宠物吗 | Support 规则查询 | 查询规则；O1 与 C1 保留 |
| 起点改成北门 | Order | 修改 O1，报价版本更新，C1 失效，重新确认 |
| 确认这单 | Order | 携带 O1 对应的最新确认 ID，消费一次并创建订单 |
| 司机到哪里了 | Support 订单查询 | 使用 O1 保存的真实订单 ID 查询，不重开下单 |

客户端展示示意；仓库提供任务与确认接口，未包含前端页面实现：

```text
当前任务：[叫车 O1 · 待确认]

我：那里天气怎样？
助手：北京南站附近的天气信息……

我：专车能带宠物吗？
助手：根据查询到的乘车规则……

订单 O1：[核对最新报价] [确认] [修改]
```

确认卡片绑定任务和报价版本，普通天气消息不携带或消费该确认。下单完成后保留聊天与订单引用，后续查询仍可在同一界面完成。

## 已实现的第一阶段与后续顺序

第一阶段支持一条未完成下单任务与日常、规则、订单查询跨轮切换；从第一版引入 `taskId`，让先后两笔订单的历史分开。当时每次请求只调用一个专家，模型返回固定 JSON `intent/action/taskId`；第二阶段统一改为 `steps` 计划，不保留旧 JSON 兼容。路由读取最近 8 条任务与 6 条聊天摘要式原文，各条近期文本最多 1,000 字符。前端提示只用于帮助选择，归属和创建授权由服务端校验。

1. 增加任务索引、状态与消息关联，记录用户/会话归属、类型、业务版本和引用。订单草稿及确认事实持久化，Redis 按任务缓存。
2. 改造每轮路由与任务绑定。ORDER 不再占住聊天；创建完成只结束任务。恢复入口和界面恢复结果能找到待办任务及其确认版本。
3. 将订单槽位、动态上下文、任务摘要、工具回查和检查点改为任务作用域。会话日志仍保存一次原始用户消息，任务关联与业务状态在检查点事务中提交。
4. 将邮箱的会话级确认门槛改为目标任务的确认门槛：普通查询可以入队；修改草稿使该任务的旧报价失效；确认校验和消费与目标任务原子结合。

会话级执行权、代次保护、有界资源和未知工具隔离先沿用 [现有邮箱](../../chat-mailbox.md)。任务等待用户期间可以切换专家；已经派发且尚未返回的业务写操作仍受临界段约束。中断后使用新请求接续已保存的任务事实，不重放原请求。

第二阶段已支持“先查天气和规则，再给我叫车”等复合请求。协调器形成有界执行计划，专家返回结构化 `TaskResult`，包含任务状态、真实业务引用、已保存消息位置及确认需求。独立只读查询可并行，修改订单与创建操作保持依赖顺序，并统一累计委派次数、期限与使用额度。

两个接入规则由 `TaskAgentRun` 实现：子任务结束不调用父请求的完成出口；子任务不入同一会话邮箱后让父执行者等待。子执行继承父请求的执行代次和取消控制，使用独立任务上下文，协调器等待真实子活动退出后才结束父请求和回收资源。工具缓存、历史列表与临界段事实分别保存。

## 验收与剩余风险

集中回归覆盖：待确认订单间插入天气和规则查询不消费确认；修改参数后旧确认拒绝；下单后原会话查询真实订单；同一聊天先后两笔订单的槽位与历史不串用；短句指代正确或进入澄清；任务视图中工具调用完整配对；从任务索引取得已保存的草稿与确认版本；双实例邮箱执行权回归。真实数据库重启及事务语义仍需集成验证。

本分支 2026-11-03 验收：22 个 Java 测试类共 110 项，106 项通过、4 项真实 MySQL 测试跳过，失败和错误均为 0；3 项评测客户端协议测试通过，离线打包成功。验证入口为 [任务对话回归](../../../src/test/java/com/fancy/taxiagent/execution/ChatTaskRoutingTest.java)、[任务状态与隔离](../../../src/test/java/com/fancy/taxiagent/tasks/ChatTaskStoreTest.java) 和 [订单工具边界](../../../src/test/java/com/fancy/taxiagent/tasks/ChatTaskToolTest.java)。

旧日志没有可靠的任务标签，不能仅按最后一次分类回填所有历史。本次迁移不回填旧日志的任务归属，旧日志继续用于展示；旧报价需新任务重新核对，不能从摘要或旧 Redis 标记生成授权。跨任务共享字段、历史归属与自然语言指代需要真实轨迹评测；框架示例和类签名不能证明本项目的业务行为已经正确。

本轮实现 `agentbase/task/`、每轮路由、任务上下文与原文隔离，保留四类 Agent 和现有可靠邮箱，没有引入框架依赖。新增迁移与任务恢复接口见 [对话事件接口](../../../src/main/resources/api/chat-v2.md)。未实际执行业务库迁移、调用真实模型、运行开源示例或测量延迟。

第二阶段已实现父子生命周期、复合请求拆分、并行只读专家、统一预算及底层下单幂等。自然语言指代、真实模型的任务选择、数据库/Redis 联调与延迟成本仍需实际评测，其他写工具和 UNKNOWN 业务核对入口仍是技术债。当前验收记录见 [会话邮箱](../../chat-mailbox.md#验证与剩余工作)。
