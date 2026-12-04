# Lease 版本回填：保护聊天缓存的旧快照

更新日期：2026-11-03。入口：[MessageMemory](../../../src/main/java/com/fancy/taxiagent/agentbase/memory/MessageMemory.java)、[RedisMemory](../../../src/main/java/com/fancy/taxiagent/agentbase/memory/RedisMemory.java)、[HeapMemory](../../../src/main/java/com/fancy/taxiagent/agentbase/memory/HeapMemory.java)。

## 一、要防止的竞态

```text
A：缓存不足 → 读取数据库旧窗口，暂停
B：新消息提交 → 追加缓存并推进版本
A：旧窗口回填 → 若无条件替换，会覆盖 B 刚追加的消息
```

普通“查完数据库再 SET”无法判断查询期间是否出现新消息。只在写回前单独 GET 版本也不够，GET 到替换之间仍能插入写入。

## 二、当前读取流程

`MessageMemory.get` 先查询 Heap，窗口不完整或数量不足时继续读低层。耗时读取之前捕获 L1 和 L2 版本；Redis 窗口不足时查询 MySQL。

```text
捕获 Heap/Redis 版本 → 读取窗口
                       ↓
        Heap：版本匹配才覆盖，记录窗口是否完整
        Redis：暂存结果 → Lua 校验版本并替换
                       ↓
            失配时放弃回填，保留较新缓存
```

`RedisMemory.overwriteIfLeaseValid` 把结果放到带随机名称的暂存 List，暂存 TTL 为一分钟；`OVERWRITE_IF_VERSION_MATCH` 原子校验当前版本并发布。旧版本不再覆盖当前数据。

L1 同样需要版本比较，因为它是优先命中层，脏 Heap 会绕过后续 Redis/MySQL。只保护 Redis 不能证明读取视图正确。

## 三、当前写入流程

`MessageMemory.save` 先保存权威消息和后台偏好待办。参与检查点事务时，Heap、Redis 追加及后台事件必须等外层提交；回滚不发布。

Redis 追加使用 `APPEND_WITH_VERSION_BUMP`，同时维护版本和有界尾部，并核对已提交批次的消息顺序。版本变化使此前捕获的回填失效。

模型历史另外按 taskId、历史版本和摘要覆盖游标分页读取权威消息，不把 Redis 尾部当作任务完整历史。Lease 只保护缓存回填，不承担用户确认或会话执行权。

## 四、完整性与版本是两种信息

版本相同表示特定保护窗口内没有观察到新缓存变更，不表示结果包含所有历史。先缓存一条再请求更大窗口，仍须按完整性和数量向低层补读。

`getAll` 只复用 Heap 的完整快照，否则读取 MySQL；Redis 不完整尾部不能因为非空就成为完整历史。缓存容量不足以驻留全文时，可以放弃缓存，不能静默丢掉权威数据。

## 五、保证范围

MySQL、Heap、Redis 没有统一事务。数据库提交到缓存追加之间、不同实例 L1、clear 和版本 key 过期都需要按整体路径验证，不能以单个 Lua 或源码注释证明全链路强一致。

`RedisMemory.expire` 分别更新历史与版本 key 的 TTL，两条命令也不是原子绑定生命周期。版本缺失按零读取，代次复用和在途回填应单独核对。

这份缓存版本不是订单超时任务的 generation/owner/租约。超时待办租约保存于 MySQL，并在订单事务中核对执行权，见 [可靠超时](17-order-timeout-delay-queue.md)。

## 六、验证与来源

上下文回归覆盖小窗口后大窗口、完整读取、并发回填、缓存容量、完整轮次和历史版本边界；模型和存储使用替身。真实多实例缓存故障、版本过期和 clear 交错仍需实际验证。

相关内容：[多层缓存](19-multi-level-cache.md)、[工具原文](20-tool-response-cache.md)、[上下文与记忆](../../context-memory.md)、[缓存竞态](../../02-cache-consistency-race.md)。官方来源：[Redis Lua](https://redis.io/docs/latest/develop/programmability/eval-intro/)、[Redis EXPIRE](https://redis.io/docs/latest/commands/expire/)。
