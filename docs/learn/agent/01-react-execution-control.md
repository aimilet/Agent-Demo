# ReAct 工具循环的停止、纠偏与恢复

本文对比 pi、Codex、DeepSeek Harness 的执行循环，并用 OpenHands 的重复检测实现补充分析，说明 TaxiAgent 可以采用的执行控制方式。它是源码调研与设计建议，不代表相关控制已经实现。

本分支随后已接入 [会话邮箱](../../chat-mailbox.md)，实现执行身份、请求期限、显式取消、完整批次检查点和多实例会话互斥。本文的停滞检测、内部纠偏和跨请求任务累计额度仍属于设计建议。

推荐保留模型根据工具结果继续探索和自然结束的能力，在执行层增加**停滞检测、一次纠偏机会、独立的资源预算和可恢复的停止状态**。总步数可作为较宽的资源上限，具体值应由业务轨迹验证；之前讨论的“8 轮、20 次调用”只是示例。

## 核对范围与版本

调研日期：2026-11-03。通过 OpenAI Docs 核对 Codex 官方说明，再读取官方仓库的核心循环、控制接口和相关文档。下表固定到实际打开过的提交快照，避免把不同时间的默认分支混成一个版本；不宣称这些提交是各仓库此刻最新的 HEAD。

| 项目 | 固定提交 | 主要核对入口 |
| --- | --- | --- |
| pi | `c9f4c7b9fcd0f3e6b5bbc35c7c9b6cda35580eb8` | `packages/agent/src/agent-loop.ts`、`types.ts` |
| Codex | `67f0994b532b8740f14b5b738af7b7b2a915b1d6` | `codex-rs/core/src/session/turn.rs`、`stream_events_utils.rs`、`tasks/regular.rs` |
| DeepSeek Harness | `ce7073d51254c26cd63b22a60835b8f948deb447` | `packages/core/agent-loop/src/agent.ts`、该包 README |
| OpenHands SDK | `07e8c26ea404b9597bfdf1a10e8ad8e97b811839` | `conversation/stuck_detector.py`、`impl/local_conversation.py`、`types.py` |
| TaxiAgent | `cb9f1c596f7fdf92efdbd79cc1b020adfe4a6e06`，`feat/context-memory` | `DailyAgent`、`OrderAgent`、`SupportAgent`、`ChatController`、`ToolCallCache` |

历史地址 `badlogic/pi-mono` 在本轮访问时重定向到 `earendil-works/pi`，下文采用重定向后的官方源码地址。Codex 的执行入口已经分拆到 `session/turn.rs`，不能沿用旧文章中的 `core/src/codex.rs` 路径。

核对依据是文档及源码的静态数据流，包括正常完成、继续调用、取消、错误和恢复路径。没有运行这些外部 Harness，也没有调用真实 Qwen、执行真实订单或测量误判率。

## 开源方案实际做了什么

| 方案 | 正常继续与结束 | 执行层提供的控制 | 本次能确认的边界 |
| --- | --- | --- | --- |
| pi | 工具批次完成后继续；没有工具及待处理输入时自然结束 | `AbortSignal`、`finishTurn`、工具前后钩子、steering/follow-up | 主循环把策略交给钩子；没有在该路径内比较重复调用和结果 |
| Codex | 工具工作或待处理输入使 `needs_follow_up` 为真；否则进入结束路径 | 取消令牌、运行中输入、上下文压缩、usage/预算处理、结束钩子 | 主循环以待完成工作安排继续；上下文压缩本身不能证明业务仍在进展 |
| DeepSeek Harness | 有工具且执行器未声明结束时继续；无工具或执行器声明结束时收尾 | `agent/pre-step`、`cancel`、steering、结构化生命周期与恢复结果 | README 明确没有内置 turn budget；结束钩子不是每步检查点 |
| OpenHands SDK | 正常 Agent 循环之外检查卡住模式 | 重复动作/结果检测、错误纠偏、`STUCK` 状态、迭代和费用上限 | 检测依靠具体事件相等规则，存在误判及漏检边界 |

### pi：提供策略入口，调用方决定何时停止

`runLoop` 的内层循环处理工具调用和 steering，外层处理自然结束后的 follow-up。一次模型响应及其工具结果完成后，`finishTurn` 可以返回结束或继续；没有返回决策时维持正常调度。错误和已取消的模型响应仍然直接退出，不能用继续决策绕过。

它还有工具执行前后的钩子，可以阻止调用并给出错误结果。工具结果的 `terminate` 提示要求当前批次所有最终结果都声明终止，才结束这条批次续接；单个工具返回该提示不一定结束整个 Agent。直接结束运行可以使用 `finishTurn` 或取消。

这说明可借鉴的基础是“循环与策略分离”和“在完整响应边界作决策”。提供这些接口并不等于已经内置了判断业务进展的算法。

来源：[pi 主循环](https://github.com/earendil-works/pi/blob/c9f4c7b9fcd0f3e6b5bbc35c7c9b6cda35580eb8/packages/agent/src/agent-loop.ts#L159)、[完成决策及工具钩子契约](https://github.com/earendil-works/pi/blob/c9f4c7b9fcd0f3e6b5bbc35c7c9b6cda35580eb8/packages/agent/src/types.ts#L93)。

### Codex：持续推进工作，并管理执行生命周期

工具输出处理把后续工作标记为 `needs_follow_up`。`run_turn` 在采样和工具完成后结合待处理输入决定是否再调用模型；需要继续且上下文达到限制时，可以压缩后接续。无需继续时才进入结束钩子。模型响应结束后记录 usage，预算处理返回的错误会进入停止路径。

执行任务持有取消令牌，部分等待通过取消感知的异步操作结束。官方 app-server 也明确提供运行中 steering 和 turn interrupt，而恢复会话是独立生命周期操作。这些机制让长任务能够被引导、停止和接续。

本次核对的主循环没有按“相同工具、相同参数、相同结果”作通用重复判断，也没有看到小固定步数作为正常完成条件。这是所读核心路径的观察，不推断所有产品配置、扩展和托管服务都没有其他限制。

来源：[后续采样与压缩](https://github.com/openai/codex/blob/67f0994b532b8740f14b5b738af7b7b2a915b1d6/codex-rs/core/src/session/turn.rs#L585)、[工具续接与取消响应](https://github.com/openai/codex/blob/67f0994b532b8740f14b5b738af7b7b2a915b1d6/codex-rs/core/src/stream_events_utils.rs#L329)、[任务取消令牌](https://github.com/openai/codex/blob/67f0994b532b8740f14b5b738af7b7b2a915b1d6/codex-rs/core/src/tasks/regular.rs#L36)、[usage 与预算处理](https://github.com/openai/codex/blob/67f0994b532b8740f14b5b738af7b7b2a915b1d6/codex-rs/core/src/session/turn.rs#L3212)、[OpenAI Docs：app-server 生命周期](https://learn.chatgpt.com/docs/app-server#lifecycle-overview)。

### DeepSeek Harness：没有内置 turn budget，检测位置必须看源码

官方 README 明确写出没有内置 turn budget。`maxParallelToolCalls` 控制一个批次的并发量，不能解释成整条任务最多执行这么多次工具。运行中的 `cancel` 使用协作式取消，`agent/pre-step` 可拒绝进入下一步。

有一个需要修正的理解：README 举出的 `agent/turn-stopping` 不是每步都会执行。源码中，普通工具批次完成且执行器未声明结束时，`step()` 返回空的结束原因；只有已有结束原因且没有下一步输入时，才触发这个钩子。因此持续调用工具的循环可能一直到不了它。

要限制这种循环，应在每步都会经过的 `agent/pre-step` 检查计数或停滞证据，并在运行期限到达时通过外部取消机制处理仍在等待的模型或工具。只在结束钩子里计数无法覆盖这条路径。

来源：[包文档的预算边界](https://github.com/deepseek-ai/deepseek-harness/blob/ce7073d51254c26cd63b22a60835b8f948deb447/packages/core/agent-loop/README.md#L198)、[每步入口](https://github.com/deepseek-ai/deepseek-harness/blob/ce7073d51254c26cd63b22a60835b8f948deb447/packages/core/agent-loop/src/agent.ts#L263)、[结束钩子条件](https://github.com/deepseek-ai/deepseek-harness/blob/ce7073d51254c26cd63b22a60835b8f948deb447/packages/core/agent-loop/src/agent.ts#L372)、[工具批次的结束原因](https://github.com/deepseek-ai/deepseek-harness/blob/ce7073d51254c26cd63b22a60835b8f948deb447/packages/core/agent-loop/src/agent.ts#L559)。

### OpenHands：提供可借鉴的重复检测和一次纠偏

所核对快照检测重复动作与观察、连续动作错误、无用户介入的连续 Agent 消息，以及交替重复模式。默认动作/观察阈值为 4、动作/错误为 3、连续消息为 3、交替模式为 6。

其中，连续工具错误达到阈值时先给一次提醒，仍然重复则进入 `STUCK`。运行层另有迭代上限和费用预算；费用统计覆盖 Agent 和整理模型。需要保留这种独立资源上限，因为重复规则无法识别所有无效探索。

来源：[重复检测](https://github.com/OpenHands/software-agent-sdk/blob/07e8c26ea404b9597bfdf1a10e8ad8e97b811839/openhands-sdk/openhands/sdk/conversation/stuck_detector.py#L94)、[默认阈值](https://github.com/OpenHands/software-agent-sdk/blob/07e8c26ea404b9597bfdf1a10e8ad8e97b811839/openhands-sdk/openhands/sdk/conversation/types.py#L127)、[提醒后继续或进入 STUCK](https://github.com/OpenHands/software-agent-sdk/blob/07e8c26ea404b9597bfdf1a10e8ad8e97b811839/openhands-sdk/openhands/sdk/conversation/impl/local_conversation.py#L719)、[迭代上限](https://github.com/OpenHands/software-agent-sdk/blob/07e8c26ea404b9597bfdf1a10e8ad8e97b811839/openhands-sdk/openhands/sdk/conversation/impl/local_conversation.py#L2262)。

不能照搬该快照的相等规则：动作比较包含 `thought`，相同调用换一种理由就可能漏检；相同观察也可能来自合法轮询。其上下文窗口错误检测函数仍直接返回否，文档字符串列出这一类场景不代表已经实现。

来源：[事件相等规则及未实现的检测分支](https://github.com/OpenHands/software-agent-sdk/blob/07e8c26ea404b9597bfdf1a10e8ad8e97b811839/openhands-sdk/openhands/sdk/conversation/stuck_detector.py#L285)。上述默认值是该项目的配置事实，未经 TaxiAgent 轨迹评测，不能直接当作本项目参数。

## TaxiAgent 现有基础与实际缺口

本节表格保留 `feat/context-memory` 在邮箱接入前的快照，基线为 `8aed120`；当前已实现的执行控制以 [会话邮箱](../../chat-mailbox.md) 为准。

| 现有机制 | 已解决的问题 | 仍然缺少的控制 |
| --- | --- | --- |
| `ContextBuilder` 每次递归检查输入预算 | 单个模型请求越过上下文预算 | 整条请求的总耗时、累计消耗和是否停滞 |
| `ToolCallCache` 的只读白名单、参数规范化、短时复用 | 同一次请求重复访问外部服务 | 命中缓存后继续反复请求模型的循环 |
| 各 Agent 手动构造调用与响应 | 工具批次回到模型时的协议关系 | 跨 Agent 一致的执行状态及停止策略 |
| `OrderAgent` 的确认屏障与恢复入口 | 下单前等待确认、保留已产生的事实 | 一般执行停止后的检查点与安全接续 |
| 会话业务锁、数据库消息事务 | 已锁定会话的业务限制及消息批次一致性 | 覆盖整段异步执行的同会话互斥 |

`DailyAgent.handleToolCalls` 在完成工具结果后直接再进入 `runLoopStep`；`SupportAgent` 和 `OrderAgent` 也有对应续接。只要每次请求都通过上下文检查，重复调用本身没有独立停止条件。[DailyAgent](../../../src/main/java/com/fancy/taxiagent/agents/DailyAgent.java#L160)

缓存复用仍为每次调用保留独立 ID、响应和归档，所以相同只读调用可以省去真实执行，却继续消耗模型请求和消息处理。写操作清空缓存是已有正确边界，应继续保留。[ToolCallCache](../../../src/main/java/com/fancy/taxiagent/agentbase/memory/ToolCallCache.java#L39)

改造前 `ChatController` 用 `CompletableFuture` 启动工作，Agent 内部自行订阅模型流，缺少统一取消状态和订阅管理。现在 `AgentRun` 负责订阅取消和真实退出，HTTP 断连只停止观察，显式停止接口才取消工作。确认等待继续保留业务含义，不能归类成卡住或自动补成“用户同意”。[持久化运行](../../../src/main/java/com/fancy/taxiagent/agentbase/execution/MailboxAgentRun.java)、[OrderAgent 确认屏障](../../../src/main/java/com/fancy/taxiagent/agents/OrderAgent.java)

## 推荐的控制方式

### 一次执行采用同一份状态

在现有 Agent 基础层集中管理一份执行状态，包含执行身份、逻辑目标、模型请求次数、工具请求次数、消耗的执行时间、usage、停止原因、取消状态和已保存的消息位置。领域 Agent 保留自己的工具分发和订单逻辑。

上下文压缩、工具缓存命中、内部纠偏和继续同一个未完成目标，都不能重置累计预算。等待用户确认属于明确暂停：停止活动执行计时，并保存已消耗的额度；回来后接续已有目标及业务事实。新的用户目标才建立新的执行统计范围。

前台请求触发的分类、领域调用和同步整理需要计入该请求的模型消耗。后台偏好提取有自己的任务预算，不把所有后台成本随意归入某一个前台请求。

### 在完整工具批次边界判断停滞

软性检测放在当前模型响应及其工具结果完成后、下一次模型请求之前，符合现有“工具执行完再决定下一步”的链路。请求次数和工具数量分开记录：一个模型响应中的多个调用是一次观察机会，但每个调用都消耗工具请求预算。

观察信息应包含工具名、规范化参数、结果类别、业务结果摘要和必要的状态版本。复用现有 JSON 对象键排序；数组顺序及有业务含义的参数不能擅自改变。实际比较要关联对应的调用 ID，但生成重复指纹时应排除调用 ID、日志时间和模型对调用的理由。长结果使用工具原文或业务摘要，不能比较带新 `callId` 的展示包装。

观察窗口必须有界。日志只在进入可疑、纠偏、停止等状态转变时记录工具名、计数和原因，不逐步输出完整参数或结果；必要的持久化摘要也应避免泄露地址、账号等敏感内容。

判断优先使用可验证的变化，例如订单槽位/状态版本改变、新增候选地点、检索文档集合更新或分页游标推进。参数或结果变了只能作为线索：模型换个无意义参数、错误多一个时间戳，并不能证明进展。当前工具大多返回字符串，稳定的错误类别和进展摘要仍需设计，不能直接依赖自由文本比较。

### 停滞先纠偏，重复持续再停止

连续出现相同调用和结果，或相同错误且没有新的业务事实时，先进入可疑停滞状态。把已得到的事实及失败原因交回模型，给一次改参数、换方法、使用已有结果作答或询问缺失信息的机会。

纠偏后仍然出现同一模式，就保存结果并停止；如果已有明确新证据，则继续。内部提醒不能重置计数，也不能反复生成提醒形成新的循环。交替重复的 A→B→A→B 应一起观察，但无需第一版就引入另一个模型给每步评分。

这里的检测是业务启发式，不能证明所有无进展路径，也不能保证零误判。首次接入可以先只记录可疑模式，用真实轨迹确定规则，再启用会改变行为的停止动作。

### 资源预算始终独立生效

即使每次调用参数都不同，也必须有本轮累计费用或 token 消耗上限、活动执行期限，以及适合业务的较宽模型请求/工具请求上限。期限和单次模型、工具超时分开设置，不能因为下一步开始就重新获得完整执行时间。

在发起模型请求和派发每个工具之前检查硬限制；缓存命中、验证拒绝仍计入工具请求数。软性停滞判断等待完整观察边界，硬取消则必须覆盖正在等待的模型或工具，不能只等它们返回才检查时间。

所有通过再次调用模型进行的整理或停止说明也会花费资源。到达硬限制后，使用已保存事实生成有界的停止说明，不能未经额度检查再发出“最后一次模型调用”。具体额度和阈值应按日常查询、下单、售后轨迹分别校准。

### 停止必须留下可接续的事实

每个完整批次保存新增调用与响应、执行统计和停止原因；保存游标随批次推进，避免结束时把先前批次重复入库。暂停确认沿用已有权威业务状态，不把摘要或纠偏文本作为下单授权。

工具未派发、已成功、已失败和执行结果未知必须分别记录。取消发生在写工具发出之后时，不能声称没有副作用，也不能恢复后盲目重试创建订单。先根据业务身份核对外部状态，再决定接续；普通只读结果可以按时效重新获取。

DeepSeek 的恢复表示区分未启动调用和结果未知的调用，并要求对可能有副作用的未知结果先核对状态，这个边界适合本项目。[恢复结果的模型视图](https://github.com/deepseek-ai/deepseek-harness/blob/ce7073d51254c26cd63b22a60835b8f948deb447/packages/core/agent-loop/README.md#L163)

```mermaid
flowchart TD
    A[恢复执行状态并检查额度] --> B[模型生成]
    B --> C{是否调用工具}
    C -->|否| D[保存并正常结束]
    C -->|是| E[参数校验与派发前检查]
    E --> F[执行工具并记录结果]
    F --> G{等待用户确认}
    G -->|是| H[保存权威状态并暂停]
    G -->|否| I[保存完整批次并观察进展]
    I --> J{达到硬限制或持续停滞}
    J -->|是| K[保存停止原因与已知事实]
    J -->|否| L{首次可疑停滞}
    L -->|是| M[给一次纠偏信息]
    L -->|否| A
    M --> A
```

图中省略异步取消分支；取消和工具超时需要贯穿 B、E、F，实际接入不能只依赖批次末尾的 J。

## 检验方案的反例

以下是静态推演的验收场景，未当作已经通过的运行测试。

| 轨迹 | 应有行为 | 防止的错误 |
| --- | --- | --- |
| 连续搜索、筛选、分页，每步拿到新地点或新页面，超过此前示例的 8 轮 | 在资源预算内继续 | 用小固定步数截断有效探索 |
| 相同查询仅交换 JSON 字段顺序，重复命中缓存 | 仍可进入停滞观察 | 把省去外部访问当作循环已经解决 |
| `getToolResponse` 的 offset 持续推进，但页面内容高度相似 | 识别游标推进 | 只看文本相似度而阻断合法回查 |
| A 与 B 两种查询来回切换，参数与结果都没有新的业务信息 | 检查交替停滞 | 只检测连续的 A→A→A |
| 相同错误调用只改了模型理由、日志时间或新的 callId | 不能据此清除停滞证据 | 把展示字段变化当成任务进展 |
| 用户明确要求等待订单状态，短时间内查询结果相同 | 按明确的轮询间隔与期限处理 | 把合法等待判作错误循环；默认放行无限轮询 |
| 一个响应给出多个相同调用，下一轮尚未看到任何结果 | 数量计入预算，停滞依据跨完整观察轮次判断 | 模型没有重试机会却已耗尽纠偏次数 |
| 起点更正后再查路线，工具名相同但权威槽位已变 | 识别状态变化并重新执行 | 阻止业务需要的重新计算 |
| 停在订单确认处，随后收到真实确认反馈 | 保存/恢复确认屏障，不计为无效等待 | 自动确认，或通过恢复入口绕过累计统计 |
| 创建订单请求发出后取消，响应未到 | 保存“结果未知”，先查订单再接续 | 把未知写操作当作未执行而重复下单 |
| 参数不断变化但没有业务进展，检测规则始终未命中 | 累计期限和额度最终停止执行 | 仅依靠重复检测而无限消耗 |

## 建议的接入顺序与剩余工作

1. 先统一执行身份、停止状态、取消传播和完整批次保存，确保结束时留下可信事实；接通模型与工具的超时边界。
2. 再增加跨批次观察和一次纠偏策略，利用现有只读分类与参数规范化，先验证误判场景。
3. 按业务轨迹确定资源额度及停滞阈值，再启用自动停止；验证确认恢复、结果未知和用户接续路径。

同一 `chatId` 的异步执行互斥是另一个必要边界：数据库消息事务和当前业务锁都不能替代覆盖读取历史、模型调用、工具执行及保存的执行权。它影响状态与统计是否可信，落地时需要一起设计；本次不展开新的分布式锁实现。

本轮完成了开源机制对比、源码与 README 的交叉核对、项目入口到结束/恢复路径的静态检查，以及上述反例推演。剩余风险是检测误判或漏检、阻塞工具不响应取消、未知写操作的副作用，以及真实 Qwen 轨迹尚未用于校准。主要技术债是四个 Agent 各自管理订阅与续接、工具结果缺少统一执行类别，以及尚无通用执行检查点。

这次调研最需要保留的经验是：**先确认控制点是否覆盖实际循环路径，再选择检测规则与停止阈值**。有结束钩子、上下文预算或工具缓存，都不足以单独解决持续工具循环。
