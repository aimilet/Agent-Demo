# 对话事件与任务接口

对话提交先可靠入队，再返回 `text/event-stream`。登录令牌继续由现有鉴权层处理；请求、任务与事件读取均验证当前用户归属。

## 提交

`POST /chat/v2/c/{id}` 发起普通聊天；`POST /chat/v2/r/{id}` 提交订单确认或修改反馈。两者使用同一 JSON DTO：

```json
{"prompt":"起点改为北门","requestId":"req_20261103_001","taskId":"order_task_001"}
```

| 字段 | 规则 |
| --- | --- |
| `prompt` | 必填非空字符串；长度受 `chat.context.user-message-max-chars` 限制 |
| `requestId` | 可选；1～64 位字母、数字、下划线或连字符，大小写敏感、全局唯一。缺省时服务端生成 |
| `confirmationId` | 确认创建订单及 `/r/{id}` 反馈必填，使用该任务最新报价的确认 ID；普通查询不带，`/c/{id}` 修改草稿可不带 |
| `taskId` | 可选；1～36 位字母、数字、下划线或连字符，引用服务端返回的任务；归属和用途由后端校验 |
| `intentHint` | 可选；`ORDER/WEATHER/DAILY/RULES/ORDER_QUERY/SUPPORT/OTHER/DANGER`，仅帮助路由，不授予工具权限 |

`id` 为 1～36 位字母、数字、下划线或连字符。已有会话使用权威记录中的规范 ID，新会话统一小写。JSON 数字、数组或对象不能隐式转换成上述字符串字段。

调用方应在第一次提交前生成并保存请求 ID。同一 ID 的重试必须保持用户、会话、文本、接口入口、确认 ID、任务提示与意图提示完全一致，返回已有事件，不重新执行；修改内容或提交下一条消息要用新 ID。入队拒绝返回受控 `error`，不会生成可靠请求。

普通文本每轮重新路由，等待下单确认时可继续询问天气、规则或订单。同一聊天保留一条未完成下单任务，先后两笔订单使用不同任务。复合请求最多拆分四个不同意图的专家步骤：独立天气、规则、订单查询和日常咨询可并行，一个业务写专家按依赖执行。前端继续提交原话，由后端生成并验证计划。

任务的只读能力同时取决于 `intent/action`：`WEATHER/RULES/ORDER_QUERY` 只允许 `QUERY`；`DAILY/QUERY` 开放地点查询、估时与估价，禁止保存地点、修改地点或下单。明确新增常用地点使用 `DAILY/NEW`，修改或删除使用 `DAILY/UPDATE`，仍受单写和前后依赖约束。分类缓存协议为 `bounded_task_plan_v4`，不会复用旧协议计划。

例如“我想去北京，大概多少钱？北京的天气怎么样？”是独立的 `DAILY/QUERY` 与 `WEATHER/QUERY`。缺出发地或具体目的地时，询价专家澄清所缺信息，天气专家继续查询；单纯咨询不生成订单。澄清答复可以完成咨询，但没有实际查询证据时不能启动依赖它的业务写步骤，查询失败也不能启动依赖写入。

## SSE 事件

每个 SSE `data:` 内为 `{"type":"...","payload":...}`。业务事件包括 `message/tool_start/notify/confirm/error`，执行与恢复事件包括 `request/task/cursor/plan/task_run`：

```text
data:{"type":"request","payload":{"requestId":"weather_001","status":"QUEUED"}}

data:{"type":"request","payload":{"requestId":"weather_001","status":"RUNNING"}}

data:{"type":"task","payload":{"taskId":"weather_task_001","intent":"WEATHER","status":"ACTIVE","version":0,"facts":{}}}

data:{"type":"notify","payload":"WEATHER"}

data:{"type":"message","payload":"北京南站天气晴。"}

data:{"type":"request","payload":{"requestId":"weather_001","status":"COMPLETED"}}

data:{"type":"task","payload":{"taskId":"weather_task_001","intent":"WEATHER","status":"COMPLETED","version":0,"facts":{}}}

data:{"type":"cursor","payload":{"requestId":"weather_001","after":7}}
```

`after` 是实际持久化事件序号，客户端使用服务端返回值，不自行按业务事件数量推算。`cursor` 不计入持久化序号，只在一页事件完整输出后发送。

请求状态为 `QUEUED/RUNNING`，以及终态 `COMPLETED/YIELDED/WAITING_CONFIRMATION/FAILED/INTERRUPTED/CANCELLED`。终态事件全部读取后关闭 SSE；`WAITING_CONFIRMATION` 表示本请求已暂停，反馈使用新请求继续；`YIELDED` 表示新消息已入队，当前请求在完整事实保存后让出。

`task.payload` 包含 `taskId/intent/status/version/facts`，按需包含 `referenceTaskId/confirmationId/orderId`。逻辑任务状态为 `ACTIVE/WAITING_CONFIRMATION/COMPLETED/CANCELLED`，结果尚未确定时显示 `QUARANTINED`。天气请求完成后，另一订单任务仍可保持待确认。内部准备与授权标记不公开。

文本可能合并成较大的块，调用方按顺序拼接。预算、存储、工具或恢复失败时返回简短 `error` 和请求终态；内部 SQL、供应商异常和完整工具结果不会作为错误原文公开。

复合请求的 `plan.payload.steps` 包含 `intent/action/taskId/question/dependsOn`，依赖引用数组中的前序步骤编号。模型计划只描述意图，实际任务身份来自随后的 `task` 与 `task_run` 事件。内部 `COORDINATOR` 是父请求任务，不能作为 `intentHint` 或模型步骤提交。

`task_run` 使用 `nodeIndex/taskId/status` 关联专家，开始事件包含 `intent`；完整结果另外包含 `reply/lastMessageId/task`。终态事实更新可只包含关联字段和最新 `task`，客户端按 `taskId` 合并，而不能将先前结果中的状态当作最终状态。`PLANNED/RUNNING` 表示子执行尚未结束，其他状态沿用请求状态枚举。某个子任务完成不表示父请求完成；父请求仍以 `request` 终态为准。

子专家文本先独立缓冲，父请求按计划顺序汇总为普通 `message`，客户端继续拼接这些文本块即可。`tool_start` 的复合专家来源带有中文意图前缀。所有专家共享父请求的模型/工具调用及 token 额度；子专家不会再次入自己的会话邮箱。

完整用户原话在聊天日志中保存一次。只读子任务的当前输入、后续历史和摘要采用对应的 `question`，不接收同轮其他子问题；业务写任务仍读取真实原话，子问题改写不能构成写入授权。取消与退款规则只由规则专家依据检索结果回答，出行咨询不提供通用取消费说法。

RULES 任务在核验前缓冲候选文本，模型仅选择本轮检索的来源 ID；服务端展示对应的完整条款与真实出处，不采用模型补写的政策正文。未选择到相关条款时返回明确的缺少依据提示；非法选择、伪造来源或未检索便回答会结束为失败，不把候选政策文字流出。其他客服业务仍保留原有回复协议。

## 订单确认

`confirm.payload` 保持原订单参数 JSON 字符串。确认卡片前的 `task` 事件包含目标任务与报价身份，随后的等待请求元数据也包含确认 ID：

```json
{"type":"task","payload":{"taskId":"order_task_001","intent":"ORDER","status":"WAITING_CONFIRMATION","version":2,"confirmationId":"quote_001","facts":{}}}
```

```json
{"type":"request","payload":{"requestId":"quote_001","status":"WAITING_CONFIRMATION","confirmationId":"quote_001"}}
```

确认按钮或修改反馈提交新请求：

```json
{"prompt":"确认这单","requestId":"accept_001","taskId":"order_task_001","confirmationId":"quote_001"}
```

只有明确同意该订单的原话才授予当前报价版本的创建权限，普通“好的”、模型摘要和意图提示不会授权。入队、领取和反馈消费均校验归属及版本；确认反馈、工具原文、消息关联与消费一起提交。修改参数使旧报价与授权失效；创建后只结束下单任务，保存真实 `orderId`，原聊天仍可查单或创建下一笔订单。

补参数与最终报价确认是两个阶段。“快车，要加急，确认继续”不附带 `confirmationId`，应先保存车型、加急信息并生成报价；即使模型将其标成 `CONFIRM`，服务端对现有未完成草稿也只按继续处理。已有报价时，聊天框中的“确认”“我确认订单”等普通消息重新展示同一报价卡，不消费授权；用户在卡片核对后再提交上述独立确认请求。没有草稿时不会把模型的 `CONFIRM` 改成新建任务。

复合原话中的子问题改写不授予权限。“查询规则并确认下单”等原话不符合独立明确确认白名单时，需要单独提交上述确认请求；查询或其他专家的返回结果不能代替用户确认。底层创建使用稳定 `task_<taskId>` 幂等键，订单和任务引用在同一个 MySQL 事务内保存，缓存发布失败不会再次插单。

天气或规则查询使用新 `requestId`，不附带订单确认 ID。例如：

```json
{"prompt":"那里天气怎样","requestId":"weather_001","taskId":"order_task_001","intentHint":"WEATHER"}
```

这里的订单 `taskId` 只提供地点来源，后端将请求绑定到独立天气任务，不消费订单报价。查看或继续待确认草稿同样使用 `ORDER_QUERY/QUERY`，保留原待答工具组，并重展同一确认卡片。普通查看请求示例：

```json
{"prompt":"查看当前下单草稿","requestId":"view_001","taskId":"order_task_001","intentHint":"ORDER_QUERY"}
```

明确的“查看当前下单草稿”入口直接路由到只读查询，不依赖模型分类。服务端成组发布原订单 `task` 和 `confirm` 事件，只有仍待确认、未隔离且拥有待答调用的报价才重展；保留原 `taskId/version/confirmationId`，不修改报价或创建订单。查看请求本身可以是 `COMPLETED`，订单任务仍为 `WAITING_CONFIRMATION`。不能把查看请求 ID 当作新报价，也不能从 `facts` 缺字段快照拼造确认授权。

## 任务索引与恢复

`GET /chat/v2/tasks/{chatId}` 返回当前用户拥有的会话任务，最多 32 项，结构同 `task.payload`，用于恢复草稿、最新确认身份与真实订单引用。服务端验证会话规范 ID 和归属。

`GET /chat/v2/restore` 检查是否存在未完成下单任务；`POST /chat/v2/restore` 恢复其会话，返回 `chatId/messages/tasks`。界面消息增加 `taskId/intent/taskIds`，共享原话只展示一次，内部专家原文保留在日志，界面显示一次父汇总；确认反馈以原话展示。旧日志任务标签为空，只保留展示，不自动回填新任务或生成下单授权。

恢复响应中的消息不包含完整报价事件。前端对有效 `WAITING_CONFIRMATION` 任务自动提交上述新的只读查看请求，完整 `cursor` 提交且最新版本匹配后才能确认；待补参数的草稿显示缺项，`QUARANTINED` 显示待核对状态，不自动重放业务写入。聊天顶部保留当前草稿入口，原生弹窗只滚动详情，确认、修改和取消按钮固定在操作区。

## 重连与停止

`GET /chat/v2/requests/{requestId}?after=0` 观察已有请求，读取序号大于 `after` 的事件。`after` 缺省为 0，必须非负且不超过已有最后事件序号。重连可以落到其他实例，只读已有结果，不重新启动模型或工具。

HTTP 断连不会取消已接受工作。保存最后完整接收的 `cursor.after`；页内断连时，丢弃游标之后的暂存展示内容再重连，避免页面重放造成重复拼接。也可从 `after=0` 重建完整展示。

`POST /chat/v2/requests/{requestId}/cancel` 无请求体，返回现有 `Result`。排队请求进入 `CANCELLED` 且不执行；活动请求记录停止意图，执行者在安全边界停止。停止成功不表示已派发业务操作被撤销，结果未知时隔离会话并提示核对。

## 领域演示入口与迁移

`/order/chat/{chatId}`、`/order/daily/chat/{chatId}` 和 `/order/resume/{chatId}` 接入同一邮箱，继续使用原固定演示用户。演示恢复接口使用上述 JSON DTO，必须带 `confirmationId`。

前端不提交摘要、token 数量、上下文游标或工具原文。新库使用更新后的 `init.sql`；已有库按顺序完成九个迁移，包含订单/工单可靠状态与索引版本，具体顺序见 [上下文与记忆](../../../../docs/context-memory.md#数据迁移与验证)，应用不会自动改库。配置、迁移、故障隔离和验证边界见 [会话邮箱](../../../../docs/chat-mailbox.md) 与 [第二阶段](../../../../docs/learn/agent/04-bounded-coordination-and-order-idempotency.md)。直接下单请求头见 [订单创建接口](order-creation.md)，用户与后台工作台的接入及验证见 [前端说明](../../../../frontend/README.md)。
