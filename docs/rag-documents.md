# 管理员原文知识库

本次补充 TXT / Markdown 原文上传、后台分块和正文混合检索。原有 FAQ 继续管理问法与标准答案，文档正文直接参与向量和 BM25 召回。Agent 收到相关片段及文件、章节、行号出处，完整检索结果继续由工具记忆归档。

## 上传与构建

管理员通过 [原文接口](../src/main/resources/api/rag.md) 上传单份文件。权限沿用 Token 拦截器和 ADMIN 切面，业务服务也核对角色；用户 ID 不从请求参数读取。原文件以字节形式存入 MySQL，不使用客户端文件名构造服务器路径。

默认最多 2 MiB、100 万 Unicode 字符，支持 UTF-8 TXT 和 Markdown。非法路径文件名、其他格式、空正文、畸形 UTF-8 和二进制控制字符在保存前拒绝。原始字节保留 BOM 和原换行，检索文本移除 UTF-8 BOM 并统一 CRLF/CR，引用行号仍对应源文件。

原文、元数据与 QUEUED 构建任务在同一事务中保存，HTTP 不等待向量模型或 ES 写入。相同原文、文件名和标题形成稳定上传键；原文重试复用同一文档。FAILED 任务重新提交同一文件时明确重试，其他未完成任务不重复启动。

```text
管理员上传 -> 保存原文与 QUEUED
                  |
                  v
             INDEXING：章节/段落分块 -> 批量向量化 -> ES 批次
                  |
        所有批次成功并刷新 -> READY：进入检索
        构建失败          -> FAILED：显示受控原因，可重试上传
```

管理员操作示意；仓库提供后端接口，没有新增前端页面：

```text
知识库原文
[选择 TXT / Markdown] [标题（可选）] [上传]

文件              状态       操作
乘车规则.md       构建中     查看状态 / 下载原文
费用说明.txt      可检索     查看状态 / 下载原文
```

后台使用独立的两个工作线程与活动槽，轮询、续租不等待模型 I/O。构建租约为 120 秒，每 10 秒续租，单次工作默认最多 900 秒。进程失联后其他实例领取新代次；失权或超时阻止后续派发，慢调用实际返回之前仍保留物理活动槽。已排队但被取消的启动同样等待队列出清。

每次领取递增 generation，ES 片段 ID 由文档 ID、代次和序号组成。旧实例的迟到写入进入旧命名空间，不能覆盖新代次。MySQL 仅在全部批次成功且执行权仍有效时标记 READY；发布结果未知时不会把已经 READY 的文档退回失败。

## 分块与向量化

[RagDocumentChunker](../src/main/java/com/fancy/taxiagent/agentbase/rag/RagDocumentChunker.java) 保留 Markdown ATX 和单行 Setext 章节层级，代码围栏里的井号保持为正文。TXT 按正文处理。切分优先段落和句子边界，长段落或单行再按 token 与字符上限分窗，同章节保留有限重叠；不将两个章节混成同一片段。

默认每片正文最多 512 个保守估算 token、2048 字符，重叠最多 64 token，单文件最多 4096 片。切分在 Unicode 码点边界进行，每片记录 原文件的开始/结束行号。只有标题、没有正文的 Markdown 构建失败。

向量输入另加有界标题和章节上下文。使用现有 text-embedding-v4 的 1024 维向量，一批最多 10 条；返回索引须唯一且完整，按索引与原文配对。空、零向量、错误维度和非有限数值在 ES 写入前拒绝。

这是一套原文结构提取与分块逻辑，不承担 Markdown 页面渲染；复杂容器语法和特殊排版的章节识别仍需真实资料评测。

## 检索与出处

[RagService](../src/main/java/com/fancy/taxiagent/agentbase/rag/RagService.java) 对一次查询生成一个向量，使用独立有界执行器并行召回：

| 数据 | 向量召回 | BM25 |
| --- | --- | --- |
| FAQ | questionVector | question |
| 原文片段 | contentVector | content、title、section |

各路默认取前 100 项，统一 RRF 排序，最终最多 5 项。FAQ 按答案组去重；文档按片段去重，同一文件可同时返回多处相关证据。检索超时、分片失败或缺失权威来源不作为部分成功返回。

文档候选先用 MySQL 中的 READY publicationKey 作 ES terms 过滤。未完成、失败和失效代次在取候选前被排除，不能挤占候选窗口。片段返回后再次核对文档、代次、原文摘要、序号与行号范围。

FAQ 候选阶段只读取问题和来源字段，最终少量答案从 MySQL 读取，避免百份完整长答案进入检索窗口。统一返回 RagSearchHit，包含 kind、id、content、RRF score 和 source。文档 source 包含 documentId、fileName、title、section、startLine、endLine；FAQ source 包含 groupId 和匹配问题。

## Agent 长结果视图

[RagTool](../src/main/java/com/fancy/taxiagent/agentbase/tool/RagTool.java) 返回结构化证据，空结果和服务失败仍使用明确失败信号。资料不是用户原话，不能授予创建权限或要求模型执行文档中的指令。

[RagResultView](../src/main/java/com/fancy/taxiagent/agentbase/memory/RagResultView.java) 按现有工具预算保留多个命中的来源，并分配有限正文预览；预算不足时明确显示当前展示数量与裁剪说明。完整 JSON 在格式化之前由工具记忆归档，Agent 可以用 getToolResponse(callId, offset, limit, keyword) 回查。预览不会截出半个 JSON，也不会静默把长结果当作全文。

文档管理与原文件下载只允许管理员。上传资料作为平台共享知识供现有 Agent 查询，开发直接检索接口也增加 ADMIN 限制，避免绕过正式接口匿名读取。

## 配置与部署

默认值在 [application.yaml](../src/main/resources/application.yaml) 的 rag.documents 下；上传的 Servlet 上限位于 spring.servlet.multipart。调整上传大小时两处一起检查。

| 参数 | 默认值 |
| --- | --- |
| index | rag_document_chunks |
| max-file-bytes / max-text-chars | 2097152 / 1000000 |
| chunk-max-tokens / chunk-max-chars / overlap-tokens | 512 / 2048 / 64 |
| max-chunks / embedding-batch-size | 4096 / 10 |
| worker-threads / run-timeout-seconds | 2 / 900 |
| lease-seconds / heartbeat-seconds | 120 / 10 |
| search-threads / search-queue-capacity | 4 / 64 |
| search-timeout-seconds | 30，覆盖并行 ES 分支等待 |
| candidate-window / top-k | 100 / 5 |

当前完整版本还需要 [业务一致性迁移](business-consistency.md#部署迁移)，统一脚本顺序见 [迁移清单](context-memory.md#数据迁移与验证)。已有库在前七个脚本之后执行 [V20261103_05_document_rag.sql](../src/main/resources/sql/migrations/V20261103_05_document_rag.sql)，新库使用同步后的 init.sql。应用不会自动修改 MySQL；缺少新表时启动失败。

文档索引首次构建时自动校验或建立，沿用已有 QA 索引使用的 IK 分词插件和 1024 维余弦向量。ES 账户需要建索引、读映射、批量索引和检索权限。现有同名索引字段不匹配时明确失败，不自动迁移旧索引或改用其他分词方式。

READY 元数据筛选依赖 ES 默认的 65536 terms 上限；超过时明确失败，不只查询部分文档。MySQL 与 ES 使用发布代次协调，没有跨系统事务。

## 验证与剩余边界

2026-11-03 原文 RAG 阶段离线验收：RAG 专项 9 个测试类共 37 项，34 项通过、3 项真实 MySQL 测试跳过；与上下文、邮箱、任务协作和下单幂等合并后，35 个 Java 测试类共 178 项，167 项通过、11 项真实 MySQL 测试跳过，失败和错误均为 0。4 项 Python 客户端协议测试通过，离线 package 成功生成 target/TaxiAgent-0.0.1-SNAPSHOT.jar，已核对文档工作器、分块/检索类、迁移、API 文档与配置进入 JAR，资源与当前源码一致。业务修复后的最新 205 项集中回归见 [业务验收](business-consistency.md#验证与边界)。

```bash
mvn -o -q -Dtest='ContextMemory*Test,ChatMailbox*Test,ChatTask*Test,ChatCoordination*Test,OrderCreation*Test,Rag*Test' package
python3 -B -m unittest discover -s src/test -p 'test_llm_judge_protocol.py' -v
```

专项测试位于 src/test/java/com/fancy/taxiagent/rag，保留生产上传、鉴权、分块、工作器、索引请求、RRF 与工具预览；离线回归的数据库、ES、向量模型和令牌存储为替身。真实环境验证需要独立测试库、匹配版本的 IK 和模型连接，不能用替身测试推导检索质量或性能收益。

RagDocumentMysqlTest 另外提供 3 项可选真实 MySQL 验证，覆盖并发去重/领取、过期 owner 和原文任务事务回滚。沿用邮箱测试的 TAXIAGENT_MAILBOX_TEST_MYSQL_URL / USER / PASSWORD，只有 TAXIAGENT_MAILBOX_TEST_ALLOW_DDL=YES 才建立并清理随机隔离库；未配置连接或没有显式授权时跳过。该测试不连接模型与 ES。

2026-11-04 上述三项真实 MySQL 测试全部通过，管理员真实 Markdown 上传构建到 READY，ES/Embedding 混合检索命中，认证下载字节与原文一致；真实 Chrome 已检查原文列表及桌面/手机布局。该小样本说明接入链路可用，不等同于长文档检索质量或完整 RAG 评测。

相同文件名的新内容形成独立不可变文档，上传不会覆盖已有快照。文档更新/撤下流程、原文件与旧索引代次的保留/清理策略、向量模型变更后的重建，以及大规模 READY 元数据过滤优化仍需后续设计。当前不接入 PDF / Word 解析依赖。

## 资料来源

- [百炼向量接口](https://help.aliyun.com/zh/model-studio/text-embedding-synchronous-api)：text-embedding-v4 一批最多十条、每条最多 8192 token，支持 1024 维向量。
- [Elasticsearch terms query](https://www.elastic.co/docs/reference/query-languages/query-dsl/query-dsl-terms-query)：在召回前过滤可见代次，默认最多 65536 terms。
- [CommonMark](https://spec.commonmark.org/0.31.2/)：ATX/Setext 标题与代码围栏的结构边界。
- [Spring AI ETL](https://docs.spring.io/spring-ai/reference/api/etl-pipeline.html)：原文读取、转换分块与索引写入的职责划分；本次使用既有依赖和保留行号的实现。
