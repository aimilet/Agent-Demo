/** 历史落库事件：只在 MySQL 成功提交后发布，后台通过会话和消息游标重新读取证据。 */
package com.fancy.taxiagent.agentbase.memory;

public record HistoryPersisted(String userId, String chatId, long throughMessageId) {}
