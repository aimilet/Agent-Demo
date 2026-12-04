# 会话关闭标记与模型执行权的区别

更新日期：2026-11-03。实现：[ChatManager](../../../src/main/java/com/fancy/taxiagent/agentbase/chatinfo/ChatManager.java) 与 [RedisScripts](../../../src/main/java/com/fancy/taxiagent/util/RedisScripts.java)。

## 一、lockChat 的当前职责

`ChatManager.lockChat` 先更新数据库聊天 locked 状态，再调用 `HASH_SET_WITH_EXPIRE` 写入 `chat:info:<chatId>` 的 `locked=true` 和六十分钟缓存 TTL。

这是业务上的会话关闭标记，不是每次模型运行获取、释放的互斥锁。Redis 标记过期后，`isLocked` 会查数据库 locked 状态，不能据此认为六十分钟后会话自动解锁。

## 二、Lua 修复了哪个窗口

```text
旧方式：HSET locked → 进程/连接失败 → EXPIRE 没执行
当前：一个 Lua 内 HSET + EXPIRE
```

字段写入与过期在一次 Redis 执行中完成，避免正常执行时留下没有 TTL 的锁标记。Lua 不把先前数据库写入也纳入原子事务；两种存储的异常路径仍要分别核对。

该脚本没有执行者 token、重入、请求代次或“仅不存在才加锁”语义，不能作为同会话两轮生成互斥的证明。

## 三、实际模型并发由邮箱控制

同会话请求进入 MySQL 可靠邮箱，在短事务内领取 owner、代次及租约。相同会话串行推进，不同会话可占不同活动槽。旧执行者失权后不能继续派发工具或写检查点。

请求响应结束不代表底层活动已退出。`AgentRun.completion` 表达请求终态，`settled` 表达真正退出；资源槽与业务写入临界段必须按实际退出回收。

订单操作另有 Redisson 订单锁和数据库业务约束，不能把它与会话 Hash 或邮箱执行权当作同一个锁。

## 四、恢复与确认

当前可恢复订单会话由任务存储查找，确认依赖持久化 taskId、confirmationId、报价版本和授权。`ChatManager.getRestorableChat` 对聊天缓存显式续期，不表示所有 GET 都续期，也不恢复旧 break 授权。

等待报价确认时允许同一聊天切换天气、规则或订单查询。创建成功结束订单任务，不再用会话关闭标记阻止所有后续意图。

## 五、核验入口与边界

检查 Hash/TTL 能验证 Redis 标记写入，不能证明执行互斥或确认安全。应另验证邮箱同会话竞争、旧代次、运行退出、重连和任务确认。

邮箱及事务回归已经离线执行，数据库与 Redis 使用替身。真实并发和故障接管仍需隔离环境验证。

相关内容：[分布式订单锁](13-distributed-lock.md)、[HITL 恢复](25-agent-hitl-state.md)、[会话邮箱](../../chat-mailbox.md)、[同会话路由](../agent/03-task-routing-and-collaboration.md)。官方来源：[Redis Lua](https://redis.io/docs/latest/develop/programmability/eval-intro/)、[Redis EXPIRE](https://redis.io/docs/latest/commands/expire/)。
