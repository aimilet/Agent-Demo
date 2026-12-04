/** 历史清空事件：在删除事务内使后台提取租约失效，旧任务不能恢复已经删除的来源。 */
package com.fancy.taxiagent.agentbase.memory;

public record HistoryCleared(String chatId) {}
