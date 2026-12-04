# 订单状态与工单创建协议

本次接口继续返回现有 Result。业务参数、权限或冲突错误使用 Result.code，调用方不能只看 HTTP 200 判断成功。

## 支付与取消

POST /order/{orderId}/pay：要求登录，付款用户从 Token 取得，业务只允许支付该用户自己的订单。请求体 payChannel 可选且为正整数，tradeNo 可选、最多 128 字符并拒绝控制字符和非法 Unicode。本接口沿用现有支付状态确认行为，未接入支付网关。

POST /order/{orderId}/cancel：要求登录，请求体只包含可选 cancelReason，最多 255 字符，拒绝控制字符和非法 Unicode。取消角色由服务端认证角色决定：USER/SUPPORT 须属于订单乘客，DRIVER 须为该订单司机，ADMIN 可以执行平台取消；实际可取消状态仍由订单状态机判断。客户端不再提交 cancelRole，不能声明系统角色绕过归属检查。

```json
{"cancelReason":"行程安排有变"}
```

司机抢单入口 POST /order/driver/accept 继续只允许 DRIVER，司机 ID 从令牌取得。热点订单锁被占用时立即返回 Result.code=409；刷新确认订单仍可接后再发起请求。数据库事务同时保存司机占用、订单归属和到达检查，不能通过换请求 ID 绕过一司机一单。

## 创建工单

POST /ticket/submit，要求登录，必须提供 Idempotency-Key。头值为 1～64 位字母、数字、下划线或连字符；服务器生成实际存储键，用户 ID 仍取令牌，忽略请求体中的创建身份。

| 字段 | 规则 |
| --- | --- |
| title | 必填，最长 128 字符，无控制字符 |
| content | 必填，最长 1536 字符，可含换行和制表符 |
| ticketType | 必填，1～5 |
| priority | 可选，默认 1，范围 1～3；只有安全问题类型 4 可创建高优先级 |
| userType | 可选，默认 1，范围 1～2 |
| orderId | 可选，正整数订单号 |

```bash
curl -X POST http://localhost:8080/ticket/submit \
  -H "Authorization: Bearer $TAXIAGENT_USER_TOKEN" \
  -H "Idempotency-Key: ticket_request_001" \
  -H "Content-Type: application/json" \
  -d '{"ticketType":2,"title":"费用核对","content":"请核对本次账单"}'
```

同用户同键同规范化参数重试返回同一工单号；同键异参返回 409。主动创建另一张工单需使用新键。缺少或非法头、字段越界返回 400。前端不能把工单创建失败响应自动改成新键重发。

Agent 的 createTicket 由服务端请求、任务和参数生成键，模型调用 ID 不参与身份。查询和后台客服操作仍沿用当前端点；转交、解决、驳回与消息发送会重新验证当前处理人和状态，已完结工单不接受继续处理。

## 幂等身份与工单状态

| 创建入口 | 服务端存储身份 |
| --- | --- |
| HTTP 订单 | `api_` 加 Idempotency-Key |
| Agent 订单 | `task_` 加订单 taskId |
| HTTP 工单 | `api_` 加 Idempotency-Key |
| Agent 工单 | `agent_` 加请求 ID、任务 ID 与规范化参数的 SHA-256 |

用户 ID 与键共同隔离。同一订单任务可以跨反馈请求核对原订单；工单工具仅对同请求、同任务、同参数生成同一身份，新用户消息可表达独立的新建动作。callId 是工具消息关联标识，不是创建幂等键。

| ticketStatus | 含义 |
| --- | --- |
| 0 | 待分配 |
| 1 | 处理中 |
| 2 | 待用户确认 |
| 3 | 已完成 |
| 4 | 已关闭 |

解决动作从处理中进入待用户确认，用户确认后完成；转交回待分配，驳回关闭。客服处理与消息写入核对当前处理人，实际更新携带旧状态和处理人；错误和冲突仍查看 Result.code。

工单列表 page/current 为 1～1000000，size 为 1～100；状态 0～4，类型 1～5，用户类型 1～2。简单状态筛选可使用有版本校验的完整索引，其他筛选仍由数据库分页。

账号分页 `POST /user/admin/page` 与客服候选 `POST /user/admin/support/page` 的 current 为 1～1000000，size 为 1～100，用户名/keyword 筛选最长 50 字符。非法范围返回 `Result.code=400`。账号及工单的数据库分页显式执行同一筛选条件的 COUNT 和 LIMIT，不依赖分页拦截器；返回 total 为匹配总数，records 最多为 size 条，同时间记录按主键倒序稳定翻页。

迁移、事务边界和验证见 [业务一致性修复](../../../../docs/business-consistency.md)。
