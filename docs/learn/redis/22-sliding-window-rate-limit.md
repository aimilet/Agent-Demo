# 用户滑动窗口与邮箱入队额度

更新日期：2026-11-03。入口：[ChatMailbox.enqueue](../../../src/main/java/com/fancy/taxiagent/service/base/ChatMailbox.java)、[ChatRateLimiter](../../../src/main/java/com/fancy/taxiagent/service/base/ChatRateLimiter.java)、[RedisScripts](../../../src/main/java/com/fancy/taxiagent/util/RedisScripts.java)。

## 一、当前限制的对象

默认每用户六十秒窗口最多三十次新消息/反馈准入。key 为 `chat:ratelimit:<userId>`，ZSet score 是请求时刻，member 是 UUID，避免同一毫秒多条请求被 ZADD 去重。

限流发生在邮箱校验身份、参数、会话归属和已有 requestId 之后，真正入队之前。已保存的同 requestId、同内容请求直接返回原记录；不同内容复用该 ID 拒绝。GET 事件重连只观察结果，不重新入队或调用模型。

## 二、Lua 原子窗口

```text
删除窗口外成员 → 当前窗口计数
                    ├─ 达到阈值 → 返回拒绝
                    └─ 未达到 → 记录本次 UUID/时间、设置 TTL → 返回剩余额度
```

清理、计数、判断与记录在一个 Lua 内完成。Java 拆成多个命令时，两次请求可能都看到最后一个名额并同时放行。

拒绝请求不作为一次新准入加入窗口。UUID 只用于窗口成员身份，不是可靠消息 requestId，也不是订单或工单的创建幂等键。

## 三、为什么使用滑动窗口

固定一分钟计数可能在前一窗口末尾和下一窗口开头集中放行两批。滑动窗口每次只统计最近六十秒内成员，减少边界突发。

窗口维护有清理成本；增大阈值会增加成员和脚本工作量。多实例时间来自应用时钟，需保持一致。Redis Cluster 或服务故障的行为应按实际部署验证。

## 四、当前失败策略

ChatRateLimiter 对空 userId、非正窗口/阈值、脚本结果为空或 Redis 异常返回放行。邮箱入口另做真实身份和参数校验，限流组件的放行不等于业务授权成功。

这属于当前可用性策略，不能描述为天然安全默认。Redis 故障可能让这一道频率限制失效，Token、执行权与其他业务入口仍有独立依赖；没有全链路无损降级承诺。

## 五、它不限制什么

三十条消息不等于三十次模型或工具调用。一条复合消息可能调用多个专家；邮箱和父请求另限制排队、活动运行、deadline 及调用/输入输出额度。

请求流结束或用户断连不能立即回收仍在执行的工作槽，资源退出以 settled 为准。跨请求任务总额度与语义停滞检测仍是剩余工作，限流不能替代业务幂等。

## 六、验证与导航

脚本与调用协议可以离线核对，真实多实例时钟、故障放行和突发负载尚未压测。应分别观察准入、排队、在途任务及实际模型/工具次数，不能只报告 HTTP QPS。

相关说明：[路由缓存](21-llm-classification-cache.md)、[会话邮箱](../../chat-mailbox.md)、[复合协作](../agent/04-bounded-coordination-and-order-idempotency.md)、[业务验收](../../business-consistency.md#验证与边界)。官方来源：[Redis Sorted Sets](https://redis.io/docs/latest/develop/data-types/sorted-sets/)、[Lua 原子执行](https://redis.io/docs/latest/develop/programmability/eval-intro/)。
