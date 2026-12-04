# 路由缓存：任务计划、上下文指纹与失效范围

更新日期：2026-11-03。入口：[ChatServiceImpl](../../../src/main/java/com/fancy/taxiagent/service/impl/ChatServiceImpl.java) 与 [ClassificationCache](../../../src/main/java/com/fancy/taxiagent/service/base/ClassificationCache.java)。

## 一、当前缓存的是什么

当前路由返回经过校验的 steps 任务计划，不只是旧 ORDER/DAILY 的单个字符串标签。每轮输入结合任务索引、近期对话和原话决定专家，旧 ORDER 不能强制覆盖新天气或规则意图。

命中缓存减少本次分类模型调用，不会跳过任务绑定、权限、依赖与确认检查。领域 Agent 和工具仍按实际计划执行。

## 二、Key 的实际输入

```text
feature：
  protocol=bounded_task_plan_v2
  taskHint、intentHint、当前任务索引
history：
  有界近期对话与任务关联信息
prompt：
  本轮用户原话
  ↓
SHA-256 指纹 → chat:classify:<contextFingerprint>:<promptFingerprint>
```

“好的”在不同草稿或查询任务中含义不同，所以不能只用 prompt 做 key。缓存实现用分隔符组合输入后计算指纹，实际字节编码和碰撞边界仍须按实现核对。

## 三、读写与模型调用

`cache.get(feature, history, text)` 未命中时调用分类模型，当前显式温度为 0.0；解析并校验计划后写入缓存。命中结果同样解析和校验，缓存值不能直接授权业务操作。

TTL 来自 ChatGuardProperties.classifyCacheTtlSeconds，默认六小时。读取不显式续期；写入保存完整计划与新 TTL。任务状态或近期对话变化会改变 key，但旧 key 仍按 TTL 清理。

GET 异常视为未命中，写缓存失败记录异常；分类模型或计划校验失败不能因此被伪装成成功。缓存异常回源不代表整个聊天在 Redis 故障下可用，认证和执行路径仍有其他依赖。

## 四、失效与成本边界

协议版本已进入 feature，但模型 ID 与完整系统提示词没有自动全部纳入 key。更换模型或提示词时需明确变更缓存版本或清理策略，不能假定所有旧计划自然失效。

温度 0.0 不证明供应商结果完全确定。命中收益取决于相同上下文再次出现的比例；多任务状态和历史变化可能降低复用率。当前没有命中率、token 或费用下降的实测数字。

## 五、与其他控制的关系

用户频率限制在 ChatMailbox.enqueue 接受新输入时执行，邮箱还限制排队和活动资源；父请求共享调用与输入/输出额度。路由缓存不能代替这些限制，也不能抑制业务写工具的重复副作用。

同会话任务隔离和复合计划的离线回归已执行，真实模型路由质量与缓存收益尚未测量。见 [任务路由](../agent/03-task-routing-and-collaboration.md)、[复合协作](../agent/04-bounded-coordination-and-order-idempotency.md) 和 [当前验收](../../business-consistency.md#验证与边界)。
