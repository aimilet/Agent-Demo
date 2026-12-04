# TaxiAgent

<div align="center">

**网约车场景的 Spring Boot 全栈实战：Redis 高并发 + 多 Agent + RAG**

一套代码、两条学习主线 —— 秒杀抢单、GEO 派单、延迟队列、缓存一致性这些 Redis 考点全部长在真实业务上；同一套业务之上，再叠一层多 Agent 编排与混合检索 RAG。

![Java](https://img.shields.io/badge/Java-21-ff6b35)
![Spring Boot](https://img.shields.io/badge/Spring%20Boot-3.5.9-6db33f)
![Spring AI](https://img.shields.io/badge/Spring%20AI-1.1.0-1677ff)
![Redis](https://img.shields.io/badge/Redis-7.x-dc382d)
![MyBatis-Plus](https://img.shields.io/badge/MyBatis--Plus-3.5.9-0052cc)
![Multi-Agent](https://img.shields.io/badge/Agents-4-orange)
![RAG](https://img.shields.io/badge/RAG-Hybrid%20Retrieval-9b59b6)

</div>

## 项目简介

`TaxiAgent` 是一个网约车业务系统 + 一个多 Agent 应用。同一套代码上有**两条相互独立的学习主线**：

| 主线 | 能学到什么 | 入口 |
| --- | --- | --- |
| **Redis 高并发** | Lua 抢单预检、数据库司机占用、GEO、成员心跳、可靠超时待办、缓存与分布式锁 | 下方 [Redis 高并发实战](#redis-高并发实战)；[Redis 学习文档](docs/learn/redis/README.md) |
| **多 Agent + RAG** | 每轮任务路由、工具调用循环、任务确认（HITL）、多层记忆、混合检索 RAG | 下方 [Agent 与 RAG 链路](#agent-与-rag-链路) |

Redis 缓存任务状态、分类结果与历史，并提供抢单预检和地理查询。订单、司机占用、超时待办、草稿确认与执行权由 MySQL 权威记录维护。

回到 Agent 这条线，`TaxiAgent` 不是“一个大 Prompt + 一个大模型”式的 Demo，而是把网约车场景拆成了清晰的执行链路：

- 入口层先做意图分类，决定应该交给哪个领域 Agent
- 领域 Agent 再进入工具循环，逐步补齐信息、调用业务能力、生成回复
- 订单链路在创建前强制进入用户确认阶段，避免“模型直接下单”
- 对话与工具结果分别做了分层缓存和持久化，控制上下文长度，同时保留可恢复能力

如果你想看一个 **更偏工程化的 Agent 应用**，这个项目的重点不在“会不会聊天”，而在：

- 怎样把 **路由、记忆、工具调用、业务状态** 串成稳定链路
- 怎样让 Agent 在 **下单、查单、售后、知识库** 之间各司其职
- 怎样把“模型生成”约束进 **可确认、可恢复、可追踪** 的业务流程

## 亮点

**Redis 高并发**

- **抢单预检与权威占用**：Lua 校验并预占司机，数据库同事务保障一司机一单；冷回填使用 NX。
- **GEO 做附近派单**：司机看到的是按距离排序，而不是按发布时间排序
- **可靠订单超时待办**：数据库租约领取与代次核对，完成确认、失败重试；截止和订单状态共同提交。
- **缓存一致性三解法对照**：延迟双删 / 墓碑 / Lease 令牌，各自解决什么、边界在哪
- **手写锁与 Redisson 并存**：同一条业务链路上两种实现，差距看得见

**Agent 与 RAG**

- **多 Agent 分工明确**：`OrderAgent`、`DailyAgent`、`SupportAgent`、`FallbackAgent`
- **每轮任务路由**：结合原话、近期对话与任务索引选择专家，等待订单确认时仍可询问天气和规则
- **双模型编排**：当前实现里，路由/分类与领域执行使用不同模型
- **订单 HITL**：下单前触发 `confirm` 事件，用户确认后再 `resume`
- **可靠会话邮箱**：同会话单执行者、跨会话并行，可靠排队并支持请求去重、重连与显式停止
- **上下文预算**：各 Agent 共用 token 预算，覆盖系统指令、工具定义、参数和结果
- **工具结果预览与回查**：短结果保真，长结果有界预览，按 `callId` 分页回查原文
- **有界多层缓存**：Heap(L1) + Redis(L2) + MySQL(L3)，完整历史从权威记录补齐
- **完整轮次压缩**：保留近期原文与未完成调用，独立持久化带来源和覆盖游标的摘要
- **后台偏好记忆**：从明确用户原话增量提取车型和回复风格，跨会话复用，支持更正与遗忘
- **混合检索 RAG**：FAQ 和文档正文的向量检索 + BM25 + RRF，片段返回文件、章节与行号出处
- **管理员原文上传**：UTF-8 TXT / Markdown，可靠保存原文和任务，后台构建完整发布后才进入检索
- **任务状态隔离**：订单草稿、报价授权、消息历史和摘要按 `taskId` 保存，下单完成后可在原会话查单或再叫车
- **复合专家协作**：最多四步，独立只读查询并行，业务写等待依赖，父请求统一额度与回复
- **底层下单幂等**：稳定任务键或 HTTP 请求头，订单、幂等结果、发布待办与任务引用同事务提交

上下文配置、数据迁移与集中回归测试见 [上下文与记忆](docs/context-memory.md)。
会话执行权、故障隔离与邮箱配置见 [会话邮箱](docs/chat-mailbox.md)，调用方接入见 [对话事件接口](src/main/resources/api/chat-v2.md)。每轮路由见 [第一阶段](docs/learn/agent/03-task-routing-and-collaboration.md)，复合协作与幂等见 [第二阶段](docs/learn/agent/04-bounded-coordination-and-order-idempotency.md)。
订单权限、抢单占用、可靠超时、客服幂等与索引完整性见 [业务一致性修复](docs/business-consistency.md)。

## 用户与管理界面

现已提供普通用户、管理员、司机和客服四类工作台：用户可对话叫车、查看订单和处理工单，管理员维护账号、订单、客服及 FAQ/原文知识库，司机完成接单和行程，客服认领与回复工单。界面按登录后的真实身份展示导航，直接调用现有接口。

前端使用原生 HTML / CSS / JavaScript 与 Python 标准库本地服务，无需安装前端框架。后端启动后可直接打开 <http://127.0.0.1:8080/>；独立开发入口为：

```bash
python3 frontend/server.py
```

打开 <http://127.0.0.1:5173>，默认代理到本地 Java 后端。登录、功能范围、稳定创建与对话重连见[前端说明](frontend/README.md)。

四角色桌面与手机界面截图保存在 [`docs/screenshots/2026-11-04/`](docs/screenshots/2026-11-04/)。

2026-11-04 已恢复本地四个数据服务、保留数据升级现有库并初始化四角色账号；36 项 JavaScript、20 项 Python 回归通过，真实 Chrome 四角色页面和桌面/手机布局通过。草稿固定在聊天顶部，确认弹窗的详情滚动与底部操作分开，已检查 390×568 小屏的按钮可见性与鼠标点击。真实 Agent 已通过“报价 → 天气切换 → 确认创建 → 查单”，真实 Java HTTP 还验证订单幂等、并发接单、模拟支付、工单流转及原文构建/检索/下载。本机验收账号保存在 Git 忽略的 `.local/validation-accounts.json`。

## 总体架构

```mermaid
flowchart LR
    U[User / Client] --> API[ChatController<br/>chat endpoint]
    API --> MAILBOX[ChatMailbox<br/>可靠入队与单会话执行权]
    MAILBOX --> CS[ChatServiceImpl]
    CS --> CLS[Classifier<br/>每轮有界 steps 计划]
    CS --> TASKS[ChatTaskStore<br/>任务状态、确认与历史引用]

    CLS -->|ORDER| OA[OrderAgent]
    CLS -->|WEATHER / DAILY| DA[DailyAgent]
    CLS -->|RULES / ORDER_QUERY / SUPPORT| SA[SupportAgent]
    CLS -->|OTHER| FA[FallbackAgent]
    CLS -->|DANGER| BLOCK[Reject]
    CLS -->|复合请求| COORD[TaskCoordinator<br/>并行查询 / 依赖检查 / 统一汇总]
    COORD --> OA
    COORD --> DA
    COORD --> SA
    COORD --> FA

    OA --> OTOOLS[Order / POI / Geo / Traffic Tools]
    DA --> DTOOLS[Weather / POI / User POI / Estimate Tools]
    SA --> STOOLS[Order Search / Ticket / RAG Tools]
    FA --> FTXT[Bounded Fallback Reply]

    OA --> EVT[AgentRun / TaskAgentRun<br/>持久化事实与父请求事件]
    DA --> EVT
    SA --> EVT
    FA --> EVT

    subgraph Memory
      H[HeapMemory]
      R[RedisMemory]
      M[MysqlMemory]
      TR[ToolResponseMemory]
    end

    subgraph Data
      MYSQL[(MySQL)]
      REDIS[(Redis)]
      MONGO[(MongoDB)]
      ES[(Elasticsearch)]
    end

    MAILBOX --> MYSQL
    EVT --> MYSQL

    OA --> Memory
    DA --> Memory
    SA --> Memory
    FA --> Memory

    OTOOLS --> REDIS
    OTOOLS --> MYSQL
    OTOOLS --> MONGO
    STOOLS --> MYSQL
    STOOLS --> ES
    DTOOLS --> REDIS
    TR --> REDIS
    TR --> MYSQL
```

## Redis 高并发实战

这里不是“把 Redis 命令挨个试一遍”，而是**每个考点都由一个真实的业务需求逼出来** —— 没有订单超时兜底的需求，就不会有延迟队列。

| 业务需求 | Redis 考点 | 用到的能力 | 代码落点 |
| --- | --- | --- | --- |
| 司机抢单（订单唯一 + 一人一单） | **秒杀预检 + 数据库约束** | Lua 预占、NX 冷回填，司机占用与订单同事务提交 | [OrderGrabService](src/main/java/com/fancy/taxiagent/service/base/OrderGrabService.java)、[DriverOrderStore](src/main/java/com/fancy/taxiagent/service/base/DriverOrderStore.java) |
| 司机端“附近订单”排序 | **GEO** | `GEOSEARCH` 按距离排序，替代 `order by create_time` | [`OrderGeoPool`](src/main/java/com/fancy/taxiagent/service/base/OrderGeoPool.java) |
| 司机在线状态 | **成员级 TTL** | 共享 GEO key 无法整体过期，改用心跳 Hash + Lua 逐成员判定与清理 | [`DriverGeoIndex`](src/main/java/com/fancy/taxiagent/service/base/DriverGeoIndex.java) |
| 订单超时处理（无人接单 / 未到达 / 未支付） | **可靠待办** | MySQL 截止、租约、代次、失败重试与完成确认 | [OrderDelayQueue](src/main/java/com/fancy/taxiagent/service/base/OrderDelayQueue.java) |
| 用户名占用查询 | **缓存穿透** | Redisson 布隆过滤器 | [`UserUsernameBloomFilterService`](src/main/java/com/fancy/taxiagent/service/base/UserUsernameBloomFilterService.java) |
| 工单统计热点 key | **缓存击穿** | 互斥锁 + 双检 + 拿不到锁时降级直查 DB | [`TicketServiceImpl`](src/main/java/com/fancy/taxiagent/service/impl/TicketServiceImpl.java) |
| 工单统计缓存期限 | **TTL 抖动** | 当日一个统计数据 key，20～30 秒 TTL；实际热点失效由互斥重建处理 | 同上 |
| 工单写操作后的脏缓存 | **延迟双删** | 回填之后再删一次，兜住「写删除被读回填覆盖」 | [`DelayedCacheEvictor`](src/main/java/com/fancy/taxiagent/service/base/DelayedCacheEvictor.java) |
| 城市编码（TTL 7 天） | **墓碑机制** | 命中墓碑时不回填，在途旧读的覆盖边界见专篇 | [CityCodeUtil](src/main/java/com/fancy/taxiagent/agentbase/amap/util/citycode/CityCodeUtil.java) |
| 聊天历史回填丢消息 | **Lease 令牌** | 版本号 + Lua 原子校验，租约失效则拒绝回填 | [`RedisMemory`](src/main/java/com/fancy/taxiagent/agentbase/memory/RedisMemory.java) |
| 订单状态机并发流转 | **分布式锁 + SQL 条件** | Redisson 续租、抢单零等待，最终状态与占用由数据库提交 | [RideOrderServiceImpl](src/main/java/com/fancy/taxiagent/service/impl/RideOrderServiceImpl.java) |
| LLM 调用配额 | **滑动窗口限流** | ZSet + Lua，避开固定窗口的 2 倍尖峰 | [`ChatRateLimiter`](src/main/java/com/fancy/taxiagent/service/base/ChatRateLimiter.java) |
| 工单池分页排序 | **ZSet 复合排序 + 版本** | SQL 版本、完整临时构建与连续增量，缺失回数据库查询 | [TicketPoolIndex](src/main/java/com/fancy/taxiagent/service/base/TicketPoolIndex.java) |
| 对话记忆 | **多级缓存** | Heap → Redis → MySQL 逐级回填 | [`MessageMemory`](src/main/java/com/fancy/taxiagent/agentbase/memory/MessageMemory.java) |

### 代码组织上的几个约定

- **通用 Lua 脚本集中在** [RedisScripts](src/main/java/com/fancy/taxiagent/util/RedisScripts.java)；创建缓存与工单索引发布使用各自组件中的原子脚本。
- **常用 key 由** [`RedisKeyConstants`](src/main/java/com/fancy/taxiagent/constant/RedisKeyConstants.java) 构造；工单日序列和临时构建 key 仍在所属组件内组合。
- **数据库负责业务约束**：订单归属、司机占用和待办执行权由同一 MySQL 事务保护；工单池与统计缓存异常时使用数据库查询，业务执行权无法确认时明确失败。

当前应用与竞态说明见 [业务应用清单](docs/01-redis-application-points.md) 和 [缓存一致性](docs/02-cache-consistency-race.md)。订单与工单创建已有数据库幂等，确认按任务版本消费；取消费用检查标记、城市墓碑、布隆重建和订单 GEO 仍有各自边界。文档按当前代码区分保护范围和剩余工作。

## Agent 与 RAG 链路

### 1. 总路由链路

仓库里的主入口是 [`ChatServiceImpl`](src/main/java/com/fancy/taxiagent/service/impl/ChatServiceImpl.java)：

1. `ChatController` 将原话与请求身份提交可靠邮箱，返回流式事件。
2. `ChatServiceImpl` 每轮结合原话、近期对话和任务索引解析固定 `steps` 计划。
3. 服务端校验任务归属、操作与依赖，单意图直接绑定任务，复合请求绑定协调任务和各专家子任务。
4. `ContextBuilder` 按任务关联读取历史、摘要和允许共享的只读事实。
5. 专家执行各自工具循环与检查点；复合查询可并行，写步骤按依赖推进，协调器统一收口。

当前路由使用 8 类标签：

| 标签 | 含义 |
| --- | --- |
| `ORDER` | 新订单创建、补参数、修改草稿与确认 |
| `WEATHER` | 天气、降水、空气质量等只读查询 |
| `DAILY` | 地点、常用地点、估时估价；`QUERY` 咨询只读，`NEW/UPDATE` 管理常用地点 |
| `RULES` | 只读知识库与业务规则查询 |
| `ORDER_QUERY` | 只读订单查询或草稿查看 |
| `SUPPORT` | 取消已创建订单、售后与工单 |
| `OTHER` | 非出行相关内容，交给通用对话 Agent |
| `DANGER` | 注入、越权、恶意请求，直接拦截 |

保留四类 Agent，同一聊天支持一条未完成订单与其他意图跨轮切换，并隔离先后两笔订单。第二阶段支持复合计划、只读专家并行、单个业务写专家按依赖执行和统一回复；创建订单仍需要独立明确确认。内部 `COORDINATOR` 只用于父请求，不是前端可提交的意图。

只读判定和工具权限同时使用意图与操作。询价和天气可作为独立的 `DAILY/QUERY`、`WEATHER/QUERY` 并行，缺起点时澄清，单纯咨询不生成订单；澄清文本不能驱动依赖写入。查看草稿使用 `ORDER_QUERY/QUERY` 重展原确认身份，恢复有效待确认会话后自动只读重建确认卡，不重放下单写操作。

补车型、加急等参数时附带“确认继续”，会先保存参数并生成报价；普通文字确认重展已有报价，正式创建仍使用报价卡。复合问题的只读专家及其后续历史只接收对应子问题，完整原话保留在聊天记录中。规则答复由服务端展示本轮选定资料的原文和出处，没有相关条款时明确说明缺少依据，不采用模型补写的取消政策。

2026-11-05 的集中回归及针对性复核共 231 项 Java 测试通过，最终报告中失败、错误和跳过均为 0，其中 22 项使用真实 MySQL；覆盖上下文、邮箱、任务协作、业务一致性及原文 RAG，新增补参数确认、跨轮子问题隔离、规则来源核验与无关资料不能驱动下单的回归。真实业务库已完成九个迁移，并执行 Redis/ES/模型接入和业务 HTTP 联调。此前 4 项评测客户端协议与 6 项 Lua 回归使用替身；本轮未做完整模型质量评测或性能测量。

### 2. 四个 Agent 的职责分工

| Agent | 负责什么 | 典型工具 |
| --- | --- | --- |
| `OrderAgent` | 新建订单、补槽位、算价、确认、创建订单 | `saveNewOrderParam`、`isNewOrderReady`、`getEstRouteAndPrice`、`createOrder` |
| `DailyAgent` | 天气、POI 搜索、地址编解码、常用地点管理、简单估时估价 | `CurWeatherTool`、`POISearchTool`、`GeoRegeoTool`、`UserPOITool` |
| `SupportAgent` | 查历史订单、取消订单、改终点、工单流转、规则问答 | `OrderSearchTool`、`TicketTool`、`RagTool` |
| `FallbackAgent` | 非业务域内容兜底，引导用户回到网约车场景 | 纯文本回复，不执行业务工具 |

### 3. OrderAgent 的完整业务链

`OrderAgent` 是这个项目最能体现“Agent 工程化”的部分。它按任务持久化订单槽位、报价与授权版本，Redis 只缓存匹配版本的状态；创建前必须经过明确的用户确认。

```mermaid
sequenceDiagram
    participant User as User
    participant API as ChatController
    participant Mailbox as ChatMailbox / MySQL
    participant CS as ChatServiceImpl
    participant OA as OrderAgent
    participant Tasks as ChatTaskStore / MySQL
    participant Tool as OrderTool / Geo / POI
    participant Order as RideOrderService

    User->>API: POST /chat/v2/c/chatId
    API->>Mailbox: prompt + requestId，可靠入队
    Mailbox->>CS: 领取执行权后路由
    CS->>CS: classify => ORDER
    CS->>OA: invoke()

    loop 补齐订单参数
        OA->>Tool: saveNewOrderParam()
        Tool->>Tasks: 保存本任务槽位与版本
        OA->>Tool: isNewOrderReady()
    end

    OA->>Tool: getEstRouteAndPrice()
    Tool->>Tasks: 保存本任务估价/里程/时间/traceId
    OA->>Mailbox: 保存检查点、确认版本和事件
    Mailbox-->>User: taskId + confirm(orderJson) + confirmationId
    Note over OA,Mailbox: 本请求进入 WAITING_CONFIRMATION

    User->>API: POST /chat/v2/r/chatId
    API->>Mailbox: 明确反馈 + 新 requestId + taskId + confirmationId
    Mailbox->>CS: 核验确认版本，领取反馈请求
    CS->>OA: resume(feedback)
    OA->>Tool: markOrderReadyForCreate()
    OA->>Tool: createOrder()
    Tool->>Order: createOrder()
    Tool->>Tasks: 保存真实 OrderId，完成本任务
    Note over User,Tasks: 聊天保留，可继续查询订单或创建新任务
    OA-->>User: 返回订单创建结果
```

这条链路里有几个关键点：

- 订单槽位和确认事实按 `taskId` 保存，不继承同一聊天中另一笔订单的状态。
- 参数或报价变化使旧确认与授权失效，重新核对最新报价。
- 等待确认时可查询天气和规则；普通“好的”不会授权创建。
- 只有携带最新 `confirmationId` 的明确同意才能创建，反馈日志与确认消费一起提交。
- 创建完成只结束下单任务，原会话保留真实订单引用。

### 4. SupportAgent 的知识与售后链

`SupportAgent` 负责把“规则解释”和“动态业务操作”分开处理：

- 静态规则问题：走 `RagTool.searchKnowledgeBase()`
- 动态订单问题：走 `OrderSearchTool`
- 售后跟进：走 `TicketTool`

RAG 部分不是单一路径检索，而是：

1. TXT / Markdown 原文进入 MySQL，后台按章节、段落与 token 预算分块并生成正文向量。
2. 查询向量复用于 FAQ 的 questionVector 和文档的 contentVector，BM25 分别搜索问题与正文/标题/章节。
3. 文档召回先过滤 READY 代次，未完成或失效构建不参与候选，四路结果用 RRF 融合。
4. FAQ 按答案组去重，文档保留多个相关片段；最终少量 FAQ 答案从 MySQL 读取。
5. Agent 取得相关片段及出处；预览保留多条来源，完整证据按 callId 回查。

这让它更像一个可控的客服支持 Agent，而不是只会“猜规则”的聊天机器人。

原文管理和直接检索要求 ADMIN，普通用户通过现有 Agent 查询平台共享知识。默认上传最多 2 MiB，见 [原文知识库](docs/rag-documents.md) 与 [RAG 接口](src/main/resources/api/rag.md)。

## 事件流设计

前端接收到的不是单次 JSON，而是一串 `AgentEvent`：

| 事件类型 | 说明 |
| --- | --- |
| `message` | Agent 的文本输出 |
| `tool_start` | 某个工具开始执行 |
| `notify` | 路由提示、状态提示或系统通知 |
| `confirm` | 订单待确认摘要，前端应进入确认交互 |
| `error` | 执行错误 |
| `task` | 任务身份、意图、状态、报价版本及真实订单引用 |
| `request` / `cursor` | 请求状态及可重连事件游标 |

这意味着前端可以把它渲染成一种 **“可见工具执行过程 + 最终回复”** 的体验，而不是纯黑盒对话。

## 记忆与数据存储

### 多层记忆

`MessageMemory` 采用分层读取、权威提交和提交后缓存发布：

- `HeapMemory`：当前聚焦对话的热数据
- `RedisMemory`：短中期缓存
- `MysqlMemory`：长期持久化消息

最近消息按 `Heap -> Redis -> MySQL` 读取，不完整的缓存窗口会向数据库补齐；专家历史按 `taskId` 关联与任务摘要游标分页读取 MySQL，并通过 `ContextBuilder` 生成受 token 预算约束的视图。写入先提交权威消息与后台待办，再追加 Heap 和 Redis 缓存。

工具原文独立归档到 `ToolResponseMemory`，历史使用短结果、有界预览或真实调用引用。`ContextCompactor` 按任务保存完成轮次的摘要，`PreferenceMemoryWorker` 静默整理用户明确的长期偏好，供后续会话优先提供选择。偏好与摘要均不替代订单槽位和用户确认。

### 数据层职责

| 存储 | 用途 |
| --- | --- |
| MySQL | 用户、订单、司机占用、可靠超时、创建幂等与 outbox、工单及索引版本、对话消息、任务草稿与确认、历史关联与摘要、工具原文、邮箱执行权与事件、偏好与提取游标、FAQ 映射、原始文档与构建发布代次 |
| Redis | 登录态与验证码、路由与任务缓存、历史与工具原文缓存、抢单预检、GEO、工单索引和统计、锁与限流 |
| MongoDB | 订单路径规划轨迹 |
| Elasticsearch | 知识库索引与混合检索 |

## 当前模型编排

从代码实现看，模型编排是分层的：

- **路由/分类模型**：由 `chat.routing.model` 配置，默认 `qwen-plus`
- **领域 Agent 执行模型**：`qwen3.8-flash`
- **Embedding 模型**：`text-embedding-v4`

四个领域 Agent 通过 OpenAI 兼容客户端调用 `qwen3.8-flash`，连接配置读取 `spring.ai.openai`；模型标识可在[阿里云百炼官方模型列表](https://help.aliyun.com/zh/model-studio/models)核对。

摘要与偏好提取明确使用 `openAiChatModel`，避免与 DashScope 分类模型装配冲突。本轮原分类标识 `qwen3-max-preview` 返回 HTTP 404，`qwen-plus` 返回 HTTP 200；这是本轮接入结果，不表示模型质量对比。

这种拆分很适合业务 Agent：

- 路由模型专注意图判定
- 领域模型专注工具调用和任务完成
- Embedding 模型专注知识检索

## 技术栈

- Java 21
- Spring Boot 3.5.9
- 原生 HTML / CSS / JavaScript，Python 3 标准库本地前端服务
- Spring AI Alibaba Agent Framework 1.1.0.0-RC2
- Spring AI OpenAI Starter 1.1.0-RC1
- MyBatis-Plus 3.5.9
- MySQL
- Redis
- MongoDB
- Elasticsearch
- DashScope
- 阿里云百炼 Qwen（OpenAI 兼容 API）

## 目录结构

```text
src/main/java/com/fancy/taxiagent
├─ agents/                 # 4 个领域 Agent
├─ agentbase/tool/         # 工具定义与业务回调
├─ agentbase/memory/       # 多层记忆与工具结果缓存
├─ agentbase/execution/    # 执行协议、MySQL 邮箱存储与活动生命周期
├─ agentbase/task/         # 任务路由、草稿、确认与历史隔离
├─ agentbase/rag/          # 原文构建、发布代次与 FAQ/正文 ES/RRF 检索
├─ agentbase/amap/         # 地图与路线能力
├─ agentbase/qweather/     # 天气能力
├─ service/base/           # 占用、待办、幂等、缓存、GEO、ChatMailbox 和 TaskCoordinator
├─ util/                   # RedisScripts（8 个通用 Lua 脚本）及通用工具
├─ constant/               # RedisKeyConstants、工具上下文与业务常量
├─ controller/             # HTTP 入口
├─ service/                # 业务服务层
├─ mapper/                 # MyBatis-Plus Mapper
├─ domain/                 # DTO / VO / Entity / Enum
└─ config/                 # 配置与系统 Prompt

src/main/resources/static/
├─ index.html                     # 用户与后台工作台入口
└─ assets/                        # 认证导航、角色视图、对话协议及样式

frontend/
├─ server.py                      # Python 本地服务与固定 API 代理
├─ README.md                      # 使用方式、接口边界和验证记录
└─ tests/                         # 离线回归、隔离 HTTP 与浏览器验收

docs/
├─ 01-redis-application-points.md   # 当前 Redis/数据库应用与事务职责
├─ 02-cache-consistency-race.md     # 当前保护机制、竞态与验证边界
├─ business-consistency.md         # 订单、抢单、客服修复及部署验收
├─ context-memory.md               # 上下文、记忆与九个迁移脚本
├─ chat-mailbox.md                 # 多实例执行权与可靠事件协议
├─ rag-documents.md                # 原文上传、构建和混合检索
└─ learn/
   ├─ redis/                        # 25 篇主题笔记，按类和方法定位代码
   └─ agent/                        # 执行控制、任务路由、专家协作与幂等
```

## 快速启动

本机使用 Docker Desktop 时，可按[本地启动说明](docs/local-development.md)配置四个基础服务、初始化数据并启用 `local` profile。`compose.yaml` 使用项目独立的数据卷与回环端口，数据库凭据由脚本生成并保存在 Git 忽略的本地文件中。

### 1. 准备基础依赖

你至少需要准备：

- MySQL
- Redis
- MongoDB
- Elasticsearch
- DashScope API Key
- 支持 `qwen3.8-flash` 的百炼 OpenAI 兼容接口 API Key
- 高德地图 Key
- 和风天气 Key & Token
- SMTP 邮箱配置

### 2. 初始化数据库

新库导入 [init.sql](src/main/resources/sql/init.sql) 和 [bus_citycode.sql](src/main/resources/sql/bus_citycode.sql)，分别包含 28 张业务表与 1 张城市代码表。SQL 文件应通过数据库客户端导入，不是直接执行的 shell 命令。

已有库按 [九个迁移脚本的顺序](docs/context-memory.md#数据迁移与验证) 处理尚未应用的迁移，不能对已初始化的新库重复套用完整迁移。应用不会自动修改 MySQL；升级前核对历史司机多单并统一切换写实例，见 [部署迁移](docs/business-consistency.md#部署迁移)。

### 3. 填写配置

修改 [`src/main/resources/application.yaml`](src/main/resources/application.yaml) 中的占位值：

```yaml
spring:
  ai:
    dashscope:
      api-key: your-dashscope-api-key
    openai:
      api-key: your-bailian-api-key
  datasource:
    url: your-database-url
    username: your-database-username
    password: your-database-password
  elasticsearch:
    uris: your-elasticsearch-url
  data:
    redis:
      host: your-redis-host
    mongodb:
      uri: your-mongodb-uri

amap:
  key: your-amap-api-key

qweather:
  url: https://your-qweather-api-host
  key: your-qweather-api-key
  token: your-qweather-api-token
```

### 4. 启动项目

```bash
mvn compile
mvn spring-boot:run
```

启动后打开 <http://127.0.0.1:8080/> 使用工作台。前端也可用 `python3 frontend/server.py` 单独启动，详见[前端启动](frontend/README.md#启动)。

## 本地调试方式

主聊天接口位于：

- `POST /chat/v2/c/{id}`：发起对话
- `POST /chat/v2/r/{id}`：恢复订单确认后的会话
- `GET /chat/v2/requests/{requestId}?after=0`：重读已有请求的持久化事件
- `POST /chat/v2/requests/{requestId}/cancel`：显式停止排队或活动请求
- `GET /chat/v2/tasks/{chatId}`：读取本会话任务及其最新确认版本
- `GET /chat/v2/restore`：检查是否存在可恢复订单会话
- `POST /chat/v2/restore`：恢复会话、任务索引及带任务标签的消息
- `POST /chat/v2/newuuid`：生成新的 `chatId`

注意：`/chat/v2/**` 接口默认需要登录态与 Token 鉴权。

如果只是本地快速体验 Agent 行为，仓库里还留了一个测试控制器：

- `POST /order/chat/{chatId}`：直接测试 `OrderAgent`
- `POST /order/resume/{chatId}`：测试订单确认恢复
- `POST /order/daily/chat/{chatId}`：直接测试 `DailyAgent`

示例：

```bash
curl -X POST http://localhost:8080/order/chat/demo-order-001 \
  -H "Content-Type: application/json" \
  -d '{"prompt":"帮我从杭州东站打车去西湖，快车，现在出发"}'
```

## 这个项目适合谁看

**想补 Redis 高并发实战的**（如果你觉得“缓存 + 分布式锁”的练习项目不够用）：

- 秒杀模型怎么用 Lua 把「判断」和「扣减」做成一步，以及为什么缓存只能做预检、DB 才是裁决者
- GEO 怎么替代 `order by create_time` 做附近派单；共享的 GEO key 为什么不能设整体 TTL
- 持久化超时待办如何用租约、代次、重试和确认避免领取后丢失任务
- 缓存穿透 / 击穿 / 雪崩各自对应哪种解法，以及**它们各自解决不了什么**
- 延迟双删、墓碑、Lease 令牌三种一致性方案的适用边界（为什么 TTL 一长，双删就失效）
- 手写锁和 Redisson 的差距，具体体现在哪几行代码上

**想做 Agent 工程化的**：

- 如何把 Agent 接进真实业务系统，而不是只停留在 prompt playground
- 如何设计一个“先分类、再执行”的多 Agent 架构
- 如何给高风险动作加上确认断点
- 如何把工具调用结果做成可追踪、可回放、可压缩的上下文
- 如何把 RAG、订单系统、工单系统放进同一条 Agent 链路

## 后续可以继续增强的方向

- 增加统一的可观测性：trace、token、tool latency、失败率
- 把路由策略从硬编码 prompt 升级为可评估配置
- 补齐 API 文档与前端事件协议示例
- 增加自动化回归集，覆盖典型订单与售后场景

---

如果你正在做一个垂直业务 Agent，这个项目的重点不是“模型多强”，而是：  
**怎样把模型放进一条能落地、能确认、能恢复、能追踪的业务链路里。**

如果你正在补 Redis 高并发的实战经验，这个项目的重点也不是“用了多少条命令”，而是：  
**怎样让每个考点都由一个真实需求逼出来 —— 而不是为了用 Redis 而用 Redis。**
