# 工具原文归档：任务隔离、有界缓存与分页回查

更新日期：2026-11-03。入口：[ToolResponseMemory](../../../src/main/java/com/fancy/taxiagent/agentbase/memory/ToolResponseMemory.java) 与 [ToolRepPointerTool](../../../src/main/java/com/fancy/taxiagent/agentbase/tool/ToolRepPointerTool.java)。

## 一、当前保存与模型视图

工具执行得到完整结果后，`recordCalling` 按真实 TaskContext 归档。历史与后续模型请求通过 ToolResultView 使用统一短表示：

| 结果 | 模型可见表示 |
| --- | --- |
| 短结果 | 原结果 |
| 长结果 | callId、有界预览与截断说明 |
| 请求内复用的只读结果 | 对真实调用结果的引用 |
| RAG 证据 | 多条来源和有界正文，完整 JSON 独立归档 |

不是等 Redis/MySQL 序列化时才把结果全部替换为纯指针。Heap、Redis 和 MySQL 读取路径使用统一视图，完整工具结果与聊天历史分开保存。

## 二、隔离与持久化

`save(callId, context, response)` 先校验用户、会话、任务与历史版本，再插入 `sys_chat_tool_repsonse`。缓存 key 包含 chatId、taskId、callId，不能将框架 callId 当全局唯一授权凭据。

读取按同一作用域查询，数据库取该调用的最新归档行。低层 save 是归档插入，不是业务幂等协议；实际创建订单和工单用独立稳定键，不能以缓存 SETNX 代替。

参与外层检查点或确认事务时，缓存须等提交后发布。事务中的数据库回查也延迟回填共享缓存，避免回滚反馈提前进入模型视图。

## 三、缓存容量与 TTL

| 配置 | 默认值 |
| --- | --- |
| 工具缓存条目数 | 二百五十六 |
| 单条最大长度 | 六万四千字符 |
| Heap 工具总长度 | 四百万字符 |
| Redis 工具结果 TTL | 二十四小时 |

Heap 按最近使用维护有界条目；大结果只放持久化层，不全部驻留 Heap/Redis。容量值是字符串长度口径，不能用作真实内存或 token 成本测量。

Redis 命中时代码显式 EXPIRE，Heap 命中没有同样的 Redis 续期；普通 GET 本身不续期。缓存过期不等于 MySQL 原文被删除，持久化保留策略是另一项工作。

## 四、回查协议

`getToolResponse(callId, offset, limit, keyword)` 只访问当前任务，参数必须符合类型和范围。offset/limit 使用 Unicode 码点，不是 UTF-8 字节或 Java UTF-16 索引。

响应包含 callId、offset、nextOffset、totalChars、hasMore。返回页自身受工具 token 预算约束；nextOffset 以真正返回的末尾为准，不能按请求 limit 跳过被截短的正文。keyword 从指定偏移之后定位，未找到时返回明确信号。

历史清空或任务版本失效后，旧 TaskContext 和回调不能读取或保存原任务结果。跨任务共享仅提供白名单事实，不提供另一任务的工具原文。

## 五、请求内复用不等于持久化缓存

`ToolCallCache` 在同一用户请求内复用只读、规范化参数相同的结果。每次调用仍保留自己的调用 ID、响应与归档；业务写入真实执行，并清除先前的复用状态。

该缓存不能让重复创建自动安全，也不能把过期天气或订单状态当永久事实。模型是否找到所需片段和 RAG 是否相关，仍需真实评测。

## 六、验证与边界

回归覆盖参数类型、Unicode 分页、页预算、nextOffset、任务隔离、完整原文和有界驻留。模型及外部存储使用替身，真实缓存故障和跨实例行为未联调。

缓存读写并非统一数据库事务；部分 Redis 异常仍可上抛，不能把归档成功等同于所有缓存收尾成功。任务归属校验、调用关联、缓存与业务幂等各承担不同职责。

相关内容：[多级缓存](19-multi-level-cache.md)、[HITL](25-agent-hitl-state.md)、[上下文与记忆](../../context-memory.md)、[原文 RAG](../../rag-documents.md)。
