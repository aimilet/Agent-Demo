# 会话邮箱

同一个 `chatId` 只保留一个活动执行者，后续请求先可靠入队；不同会话共享线程与活动槽并行执行。MySQL 短事务负责入队、领取、检查点和结束，模型调用与业务工具不放进长数据库事务。这个改造减少等待线程和重复执行，不改变同会话依赖操作必须按序推进的业务约束。

## 分层与数据流

| 职责 | 实现入口 |
| --- | --- |
| 参数绑定、鉴权、SSE、重连与停止 | `controller/ChatController`、`domain/dto/ChatParamDTO` |
| 入队限流、活动槽、跨实例领取和续租 | `service/base/ChatMailbox` |
| 每轮路由与业务工具循环 | `service/impl/ChatServiceImpl`、`agents/` |
| 任务草稿、确认版本与历史关联 | `agentbase/task/ChatTaskStore`、`MySqlChatTaskStore` |
| 有界计划、并行只读专家与统一回复 | `service/base/TaskCoordinator`、`agentbase/task/TaskPlan` |
| 输出、检查点、工具临界段和真实退出 | `agentbase/execution/AgentRun`、`MailboxAgentRun`、`TaskAgentRun` |
| 业务创建幂等、编号段与可恢复发布 | `service/base/OrderCreationStore`、`OrderIdAllocator`、`OrderCreationPublisher` |
| 权威请求、执行代次和事件日志 | `agentbase/execution/ChatMailboxStore`、`MySqlChatMailboxStore` |

```text
任意 HTTP 实例
  -> 校验输入、会话归属、请求身份及确认版本
  -> MySQL 按会话顺序入队，保存 QUEUED 元数据
  -> 领取单会话执行权，保存 RUNNING 与递增 epoch
  -> 每轮路由并绑定 taskId / 任务上下文 / 模型生成 / 顺序工具批次
  -> 在短事务中保存完整检查点和事件
  -> 完成、让出、等待确认、失败或中断

任意 HTTP 实例 -> 按 requestId + after 重读事件，不重新执行
显式停止      -> 保存取消意图 -> 执行者在安全边界停止
```

调度线程只查询待办与续租，启动线程负责同步路由及异步模型启动。`invoke()` 返回时不释放活动槽：请求终态使用 `completion()`，同步启动或模型回调真正退出使用 `settled()`。慢工具尚未返回时，即使事件流已经结束，也不能提前回收槽位并无限积累新的工作。

## 请求与事件

[对话事件接口](../src/main/resources/api/chat-v2.md) 定义提交、重连及停止协议。普通提交可以继续只发送 `prompt`，服务端会生成请求 ID；需要可靠重试的调用方应在第一次提交前生成并保存 `requestId`。

同一 ID、用户、会话、文本、入口、确认 ID、任务提示与意图提示完全相同的重试复用已有请求；改动任何内容都要使用新 ID。请求 ID 全局唯一且大小写敏感，长度为 1～64，只允许字母、数字、下划线和连字符。已有会话使用 `sys_chat` 中的规范 ID，新会话统一小写，避免会话执行键和 Redis 状态形成大小写别名。

业务事件仍为 `type/payload`，包括 `message`、`tool_start`、`notify`、`confirm`、`error`。`request` 元数据关联请求状态，`task` 返回实际任务身份、状态与报价版本，`cursor` 给出本页最后一个持久化事件序号。文本块有界合并后保存，确认和工具事件前、正常结束时先保存已收到的文本；Unicode 代理对不能被切成两个独立事件。

HTTP 断连只取消观察。重连 GET 只读持久化事件，不调用模型或工具；客户端应保存最后完整接收的 `cursor.after`。页内断连会重放尚未确认的页面，调用方需要丢弃游标之后的暂存展示内容后重读，或从 `after=0` 重建该请求的展示，避免重复拼接文本。

## 新输入与订单确认

用户消息先保存检查点。模型结束和工具批次之间检查邮箱中的新普通消息：完整事实保存后进入 `YIELDED`，下一请求读取最新权威历史。未派发的旧参数工具获得明确的“本次未执行”响应，保持工具调用与结果按 ID 配对；已派发的调用等待返回，不把用户修改交给另一条重叠执行链。

订单确认的 `confirmationId` 使用产生报价确认的请求 ID，由订单任务保存。普通天气、规则或查单消息可以不带确认 ID，不会消费另一任务的报价；查看或继续待确认草稿使用独立 `ORDER_QUERY/QUERY`，重发原订单任务与确认卡，保持报价版本和待答调用。恢复后自动只读查看有效待确认草稿，隔离或缺报价的快照不能生成确认授权。修改草稿可以从普通入口提交，由服务端绑定实际订单及其待确认调用，原反馈完成配对后旧报价失效。

确认与 `/r/{id}` 参数反馈必须携带最新报价 ID。入队与领取都验证归属及有效性，反馈进入短事务时再次校验并消费；排队中的重复旧确认无法重复授权。只有明确同意当前报价的原话授予对应草稿版本的创建权限，“好的”和模型意图标签不能授权。尚未消费反馈就中断时保留原任务确认。

聊天日志、任务关联、确认消费和工具原文归档一起提交，缓存与偏好事件提交后发布；历史清空与检查点统一先锁邮箱所有者、任务，再锁聊天消息批次；检查点游标及真实消息 ID 按事务完成状态更新。提交结果未知时不自动补写事实，任务与会话均保持隔离。订单创建只完成下单任务，原会话仍可以继续查询。

复合请求先同事务绑定计划与所有子任务，原话一次保存并关联多个任务。只读专家各自使用 `TaskAgentRun`，不结束父请求，也不入自己的会话邮箱。父请求等待全部子工具、回调和排队启动真实退出后收口；所有子任务共用调用额度与取消控制。子文本先私有缓冲，最终按计划顺序拼接，恢复界面只展示原话与父汇总。具体规则见 [第二阶段设计](learn/agent/04-bounded-coordination-and-order-idempotency.md)。

能力判定由 `TaskToolPolicy` 共用：`DAILY/QUERY` 的地点与询价咨询可与天气独立并行，schema 和实际分发都禁止写工具；地点新增和修改仍是串行写步骤。缺起点的咨询可以返回澄清，但业务写依赖必须另有成功的真实查询证据，不能把澄清文本当成满足前置条件。

调用方状态示意如下；本次提供接口能力，未新增前端页面：

```text
[发送消息] -> 已接收 / 排队 -> 处理中 [停止]
                             |
                             +-> 完成，显示已保存的回复
                             +-> 已接收新消息，按最新信息继续
                             +-> 核对报价 [确认] [修改]
                             |      携带 taskId + 最新 confirmationId，提交新 requestId
                             |      待确认时仍可发送天气 / 规则等普通消息
                             +-> 中断 / 失败，保留已保存内容与受控原因

连接断开 -> 使用 requestId 和最后的 after 重连
```

## 故障与隔离

执行权包含随机所有者和递增 `epoch`，续租使用数据库时钟。旧代次无法输出、提交检查点或释放新代次的执行权。缺少迁移时启动失败，不退回进程内队列。

已经开始的请求不自动重放。租约失效且没有工具临界段时，将旧请求标为 `INTERRUPTED`，后续未开始请求可以领取；所有工具批次和确认恢复均保守记录临界段。临界段中失联或停止时隔离会话，并明确将已排队但未执行的消息标为失败，防止它们永久等待或被误认成成功。

原执行者真正返回且成功保存完整事实后，可以结束自己的临界段；不会清理新的执行代次。写工具未返回、工具结果未知或检查点提交结果未知时不自动解除隔离。没有返回的执行者不会被租约自动重放，需要先核对业务状态。

第二阶段已补齐创建订单的数据库幂等键：同用户同稳定键最多一笔订单，任务引用与订单结果一起提交，Redis 发布失败由 outbox 接续。工单创建已补充稳定键与同事务结果，见 [业务修复](business-consistency.md)；其他写动作仍需各自的幂等和核对能力。显式停止不会撤销已经发出的业务操作；请求期限取消模型订阅并阻止后续派发，但不承诺强制终止底层阻塞 I/O。

## 配置

默认值位于 [application.yaml](../src/main/resources/application.yaml)，前缀为 `chat.mailbox`：

| 配置 | 默认值 | 含义 |
| --- | --- | --- |
| `worker-threads` | 4 | 同步路由与异步启动线程数 |
| `max-active-runs` | 32 | 单实例活动槽，包含尚未真正退出的运行 |
| `queue-capacity` | 64 | 内存启动队列上限，拒绝后保留数据库待办 |
| `pending-per-chat` | 32 | 单会话等待请求上限，满时拒绝新提交 |
| `poll-millis` | 250 | 待办与事件页面轮询间隔 |
| `lease-seconds` / `heartbeat-seconds` | 30 / 5 | 执行租约及续租间隔 |
| `run-timeout-seconds` | 300 | 单请求活动执行期限 |
| `max-wait-seconds` | 600 | 请求排队期限，活动槽满时也独立检查 |
| `event-page-size` | 64 | 一页最多读取的事件数 |
| `event-max-chars` | 1,000,000 | 请求事件 JSON 的累计字符预算 |
| `message-chunk-chars` | 512 | 文本块合并大小 |
| `max-delegations` | 4 | 单个父请求的专家委派上限 |
| `max-model-calls` / `max-tool-calls` | 16 / 48 | 分类和子专家共用的真实调用次数 |
| `total-input-tokens` | 524,288 | 模型输入保守估算的请求累计上限 |
| `reserved-output-tokens` | 65,536 | 各次模型输出上限的累计预留 |

配置在启动时检查容量、页长、期限和续租关系。服务端终态元数据与受控错误可在事件保存预算用完后追加，避免把被截断的输出标为正常完成。单条用户输入仍受 `chat.context.user-message-max-chars` 约束，模型输入仍受已有 token 预算约束。

## 数据迁移

新数据库使用已更新的 [init.sql](../src/main/resources/sql/init.sql)。已有数据库在三个上下文迁移之后依次执行 [邮箱](../src/main/resources/sql/migrations/V20261103_01_chat_mailbox.sql)、[任务](../src/main/resources/sql/migrations/V20261103_02_chat_tasks.sql)、[下单幂等](../src/main/resources/sql/migrations/V20261103_03_order_creation.sql)、[子任务协作](../src/main/resources/sql/migrations/V20261103_04_agent_coordination.sql) 和 [原文 RAG](../src/main/resources/sql/migrations/V20261103_05_document_rag.sql) 和 [业务一致性](../src/main/resources/sql/migrations/V20261103_06_business_consistency.sql) 迁移，应用不会自动改库。

迁移增加 `sys_chat_mailbox`、`sys_chat_mailbox_request` 和 `sys_chat_mailbox_event` 三表，分别保存执行权、可靠请求和有序事件。任务迁移增加任务状态、历史关联与任务摘要三表，请求保存输入提示和实际任务绑定，工具原文增加任务列；确认版本从邮箱会话行移到订单任务。必须通过同一个权威 MySQL 数据源与事务管理器协调，不以本地内存或 Redis 锁代替提交事实。本次未实际执行任何业务数据库迁移。

执行权约束要求所有聊天实例和写入口接入此版本，订单编号也要求统一切换至 MySQL 编号段，旧版本执行链不会参与新约束。迁移不为升级前的等待确认自动生成请求身份；这些旧确认需重新生成报价或开启新会话确认。

## 验证与剩余工作

2026-11-04 本地真实数据库与前端联调完成九个迁移，集中回归及分页专项当前共 224 项通过，其中原 8 项真实邮箱 MySQL 测试全部通过。下方 2026-11-03 的数量为历史记录。

集中回归使用真实调度器、运行控制、领域 Agent、MVC/Jackson/SSE 绑定与 Spring 事务生命周期，模型和外部存储提供测试替身，任务场景保留真实订单工具并替换其外部业务服务：

```bash
mvn -o -q -Dtest='ContextMemory*Test,ChatMailbox*Test,ChatTask*Test,ChatCoordination*Test,OrderCreation*Test,Rag*Test,Business*Test' test
mvn -o -q -Dtest='ContextMemory*Test,ChatMailbox*Test,ChatTask*Test,ChatCoordination*Test,OrderCreation*Test,Rag*Test,Business*Test' package
```

覆盖双实例同会话串行、不同会话并行、真实活动退出、去重与重连、归属与格式校验、排队容量和期限、执行器拒绝、取消、旧代次失权、工具失联/严重错误、检查点回滚及未知提交、提交后缓存失败、新输入让出、工具配对、确认消费和 Unicode 边界。

2026-11-03 第二阶段历史验收：26 个 Java 测试类共 140 项，132 项通过，失败和错误均为 0，8 项真实 MySQL 测试因未提供测试库而跳过；`package` 成功生成 `target/TaxiAgent-0.0.1-SNAPSHOT.jar`，已检查新协调类、幂等存储、迁移及 API 文档包含在 JAR 中。业务修复后的集中回归为 42 类共 205 项，190 项通过、15 项真实 MySQL 测试跳过，最新构建及 Lua 验证见 [业务验收](business-consistency.md#验证与边界)。

任务回归新增报价后天气/规则查询、普通“好的”不授权、修改后旧确认拒绝、同调用 ID 的多轮报价配对、下单后查真实业务引用、第二笔订单隔离、草稿查看与取消、跨用户任务拒绝、摘要与工具原文隔离、历史清空加锁顺序、反馈回滚及未知提交隔离。测试保留生产路由、Agent、上下文、任务存储及订单工具；模型、JDBC、Redis 与外部业务服务使用替身。

第二阶段新增实际重叠的天气/规则工具、依赖成功后才报价、空结果或无查询证据阻止写步骤、原话唯一保存与统一恢复、共享模型额度、取消等待真实退出、非法计划与跨用户子任务整组拒绝。规则空结果/不可用和天气预警未返回的场景保留实际工具代码，供应商服务使用替身。

底层幂等回归保留真实订单服务、幂等存储和 Spring 事务，覆盖同键复用/异参拒绝、两个实例并发准备、过期 owner 禁止提交、准备失败重试、UNKNOWN 重读、订单/任务引用共同回滚、编号段不重叠、短订单号查询不被待确认草稿覆盖、HTTP 身份与必填头校验，以及发布失败保留待办和已流转状态不回退。JDBC 和 Redis 仍为替身，不等同于真实服务器事务或 Lua 执行验证。

评测客户端同步到 8 类意图和任务确认协议，并保留复合计划与子运行事件，4 项 HTTP 替身测试通过：

```bash
python3 -B -m unittest discover -s src/test -p 'test_llm_judge_protocol.py' -v
```

这 4 项只验证客户端协议，包括复合请求使用订单任务而非父协调任务的确认身份，没有运行真实模型轨迹评测。

另有 8 项可选真实 MySQL 测试，验证数据库行锁、代次、确认事务、ID 规范，以及同键下单并发、订单/任务共同回滚、子任务失联隔离和共享预算预留。测试会创建并清理随机隔离库，需要显式提供 `TAXIAGENT_MAILBOX_TEST_MYSQL_URL`、`TAXIAGENT_MAILBOX_TEST_MYSQL_USER`、`TAXIAGENT_MAILBOX_TEST_MYSQL_PASSWORD`，并设置 `TAXIAGENT_MAILBOX_TEST_ALLOW_DDL=YES`。连接 URL 不接受内嵌账号口令。没有授权的临时测试库时跳过这些测试。

本次没有可用的真实 MySQL/Redis、模型与完整登录下单环境；替身测试不证明生产数据库并发语义、真实工具的幂等性或吞吐/延迟收益。后续仍需实际迁移与并发事务验证、模型/工具联调及性能测量。

剩余技术债为其他业务写工具的权威幂等、UNKNOWN 的业务核对入口、语义停滞检测及跨请求任务总额度、阻塞 I/O 的停止能力，以及已完成请求、幂等记录和事件的保留/清理策略。原固定用户的匿名领域演示入口继续存在；实际业务接口仍使用原鉴权。本次没有引入新依赖；任务存储与业务订单仍保持原分层，通过准备/提交接口共享最终事务。

## 设计来源

- [MySQL 锁定读](https://dev.mysql.com/doc/refman/8.4/en/innodb-locking-reads.html)：行锁随事务结束释放，模型与外部工具不能占据长事务。
- [Spring TransactionTemplate](https://docs.spring.io/spring-framework/reference/data-access/transaction/programmatic.html)：短事务内协调执行身份、检查点和终态。
- [Spring TransactionSynchronization](https://docs.spring.io/spring-framework/docs/current/javadoc-api/org/springframework/transaction/support/TransactionSynchronization.html)：提交后发布缓存；用完成状态区分提交、回滚与未知结果。
- [Reactor Sinks](https://projectreactor.io/docs/core/release/reference/coreFeatures/sinks.html)：内存订阅的结束或取消不能代替持久化请求的执行生命周期。
- [Redis 分布式锁与失权边界](https://redis.io/docs/latest/develop/clients/patterns/distributed-locks/)：长任务失权需要权威写入端的代次保护，外部副作用仍需幂等。
