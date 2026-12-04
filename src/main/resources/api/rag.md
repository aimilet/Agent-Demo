# 管理员原文与统一知识检索接口

管理员使用既有 Authorization: Bearer 或 X-Auth-Token 登录令牌。原始文档管理要求 ADMIN，服务器不会采用请求体中的用户 ID。

## 上传原文

POST /rag/documents，Content-Type 为 multipart/form-data。

| 字段 | 规则 |
| --- | --- |
| file | 必填且只能一份；UTF-8 TXT 或 Markdown（.txt / .md），默认不超过 2 MiB |
| title | 可选，最长 128 字符；缺省使用文件名去掉扩展名 |

文件名不能带路径、控制字符或超过 128 字符。正文不能为空，默认最多 100 万 Unicode 字符。保留原始字节，检索文本规范化 BOM 与换行。

```bash
curl -X POST http://localhost:8080/rag/documents \
  -H "Authorization: Bearer $TAXIAGENT_ADMIN_TOKEN" \
  -F "file=@乘车规则.md" \
  -F "title=乘车规则"
```

返回现有 Result 协议，data 包含 document 和 reused：

```json
{
  "code": 200,
  "message": "success",
  "data": {
    "document": {
      "documentId": "c2a7de40-43a1-4b11-a1b0-b31f7c84e3a8",
      "fileName": "乘车规则.md",
      "title": "乘车规则",
      "sizeBytes": 2048,
      "textChars": 900,
      "lineCount": 32,
      "chunkCount": 0,
      "status": "QUEUED"
    },
    "reused": false
  }
}
```

上传响应只表示原文与任务已可靠保存。状态为 QUEUED、INDEXING、READY 或 FAILED；READY 才进入知识检索。FAILED 返回受控 failure；相同文件、名字和标题再次上传可重试失败任务，已完成或正在执行的同一上传复用原文档。

相同文件名但内容变更会生成新的文档快照，上传不覆盖已存在原文。后台索引代次与租约不由前端提供。

## 状态、列表和下载

| 接口 | 返回 |
| --- | --- |
| GET /rag/documents?page=1&size=10 | Result.data 为文档分页，size 为 1～100 |
| GET /rag/documents/{documentId} | Result.data 为文档元数据与最新构建状态 |
| GET /rag/documents/{documentId}/original | 原始文件字节，以 UTF-8 纯文本附件返回 |

documentId 使用服务器返回的 UUID。原文下载要求 ADMIN，文件名用于 Content-Disposition，服务端不据此查找磁盘路径。

缺失文件、非法格式、编码、标题或分页参数返回 Result.code=400；未登录为 401，非管理员为 403，文档不存在为 404。Servlet 超大上传返回 HTTP 413 及 Result.code=413，错误媒体类型返回 HTTP 415 及 Result.code=415。其余业务错误沿用当前 HTTP 200 的 Result 协议，调用方需读取 code。

## 统一检索

GET /rag/search?question=取消订单有什么费用，要求 ADMIN。参数非空，最长 2048 字符，拒绝非法 Unicode 和换行、制表符以外的控制字符。结果同时包含 FAQ 与已发布文档片段：

```json
{
  "kind": "DOCUMENT",
  "id": "c2a7de40-43a1-4b11-a1b0-b31f7c84e3a8:1:0",
  "content": "司机接单后的取消费用按以下规则处理……",
  "score": 0.032,
  "source": {
    "documentId": "c2a7de40-43a1-4b11-a1b0-b31f7c84e3a8",
    "fileName": "乘车规则.md",
    "title": "乘车规则",
    "section": "订单 > 取消规则",
    "startLine": 12,
    "endLine": 18
  }
}
```

FAQ 的 kind 为 QA，source 为 groupId 与匹配 question，content 为权威标准答案。score 是 RRF 排序分数，不是回答可信度或概率。同一文档可以返回多个不同片段。

原有 /rag/qa/* 和 /rag/admin/qa/* FAQ 管理接口继续负责问答，/test/rag 开发检索也要求 ADMIN。普通用户通过已有 Agent 的 searchKnowledgeBase 使用平台共享知识。

Agent 工具返回结构化 query/hits；模型看到有预算的片段与来源预览，完整证据通过已有 callId 回查。原文是资料数据，不能授予下单确认或触发管理员上传。

部署迁移、构建状态、索引权限和验证边界见 [原文知识库](../../../../docs/rag-documents.md)。
