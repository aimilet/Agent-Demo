/** 历史消息映射：按消息 ID 分页读取权威记录，支持摘要与后台记忆的增量游标。 */
package com.fancy.taxiagent.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.fancy.taxiagent.domain.entity.ChatMessage;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.util.List;

@Mapper
public interface ChatMessageMapper extends BaseMapper<ChatMessage> {
    @Select("SELECT user_id FROM sys_chat WHERE chat_id=#{chatId} LIMIT 2")
    List<String> owners(@Param("chatId") String chatId);

    /** 同一会话的批次串行分配 ID，避免后台游标跳过较晚提交的较小 ID。 */
    @Select("SELECT chat_id FROM sys_chat_context_snapshot WHERE chat_id=#{chatId} FOR UPDATE")
    String lockAppend(@Param("chatId") String chatId);

    @Select("SELECT id, chat_id, message_text, created_at FROM sys_messages "
            + "WHERE chat_id=#{chatId} AND id > #{cursor} ORDER BY id ASC LIMIT #{limit}")
    List<ChatMessage> readPage(@Param("chatId") String chatId, @Param("cursor") long cursor,
            @Param("limit") int limit);

    @Select("SELECT m.id, m.chat_id, m.message_text, m.created_at FROM sys_messages m "
            + "JOIN sys_chat c ON c.chat_id=m.chat_id WHERE c.user_id=#{userId} "
            + "AND m.chat_id=#{chatId} AND m.id > #{cursor} ORDER BY m.id ASC LIMIT #{limit}")
    List<ChatMessage> readUserPage(@Param("userId") String userId, @Param("chatId") String chatId,
            @Param("cursor") long cursor, @Param("limit") int limit);
}
