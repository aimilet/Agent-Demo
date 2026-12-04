# 订单创建与幂等请求头

`POST /order` 使用既有登录鉴权，创建请求必须携带 `Idempotency-Key`。同一次下单的所有重试使用相同键，新下单意图使用新键。

```http
POST /order
Idempotency-Key: ride_20261103_001
Content-Type: application/json
```

```json
{
  "vehicleType": 1,
  "isReservation": 0,
  "isExpedited": 0,
  "startAddress": "南门",
  "startLat": 39.9,
  "startLng": 116.4,
  "endAddress": "北京南站",
  "endLat": 39.865,
  "endLng": 116.378
}
```

| 输入 | 规则 |
| --- | --- |
| `Idempotency-Key` | 必填；1～64 位字母、数字、下划线或连字符，区分大小写 |
| `vehicleType` | 1/2/3，缺省为 1 |
| `isReservation/isExpedited` | 0/1，缺省为 0 |
| `scheduledTime` | 预约单必填，时间格式沿用现有 JSON 时间序列化规则 |
| 起终点经纬度 | 必填有限十进制数；纬度 ±90、经度 ±180，有效精度与长度受业务校验限制 |
| 起终点地址 | 最长 255 字符；缺省时尝试逆地理编码，仍未取得地址则明确失败 |

用户身份从登录上下文取得，忽略请求体 `userId`。`creationKey` 是不可由 JSON 设置的内部字段；服务器使用 `api_<Idempotency-Key>` 命名空间。路线引用、距离、倍率和价格由服务端重新计算，请求体同名字段不能决定实际下单金额。

成功仍返回现有 `Result`，`data` 为订单号字符串：

```json
{"code":200,"message":"success","data":"1001","total":0}
```

同用户同键同有效参数已提交时返回原订单号，不再规划路线或插入订单。同键异参，或该键仍在外部准备阶段时返回 `Result.code=409`；前者使用新键提交新的下单意图，后者使用原键稍后重试。缺少请求头、非法键和 JSON 绑定错误返回 `Result.code=400`。当前全局异常处理沿用 HTTP 200 的 `Result` 协议，客户端必须读取 `code` 判断结果。

准备阶段超过 300 秒可由新 owner 接续，旧 owner 不得提交。明确准备失败保留键和指纹，释放自己的准备租约；响应丢失或提交结果未知时继续使用原键重试，不能自动改用新键。

最终订单、幂等结果、首次超时待办和发布 outbox 在一个 MySQL 事务中提交。Redis 状态与附近订单 GEO 随后可重复发布；超时待办由 MySQL 租约工作器处理，Redis 故障不删除权威计时记录。保证范围为同用户同稳定键最多一笔订单，不对不同键的相同请求做内容去重。

Agent 创建同样走该存储，使用稳定 `task_<taskId>`，并在最终事务中保存任务的真实 `orderId`。独立明确确认与最新报价版本仍由 [对话接口](chat-v2.md) 校验。

升级需要统一更新所有创建实例，并执行下单幂等与编号段迁移。业务库不会由应用自动修改，设计与验证边界见 [第二阶段说明](../../../../docs/learn/agent/04-bounded-coordination-and-order-idempotency.md)。

订单支付、取消和工单创建的新协议见 [业务一致性接口](business-consistency.md)。
