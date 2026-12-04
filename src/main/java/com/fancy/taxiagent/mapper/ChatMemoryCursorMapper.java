/** 偏好提取进度：仅数据库会话所有者可初始化，并用游标和版本保证增量提交。 */
package com.fancy.taxiagent.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.fancy.taxiagent.domain.entity.ChatMemoryCursor;
import org.apache.ibatis.annotations.*;

import java.util.List;

@Mapper
public interface ChatMemoryCursorMapper extends BaseMapper<ChatMemoryCursor> {
    /** 重复键分支明确限定目标表字段，避免 INSERT SELECT 的会话源表造成 user_id 歧义。 */
    @Insert("INSERT INTO sys_chat_memory_cursor(chat_id,user_id,processed_message_id,pending_message_id,revision) "
            + "SELECT c.chat_id,c.user_id,0,#{through},0 FROM sys_chat c WHERE c.chat_id=#{chatId} "
            + "AND c.user_id=#{userId} AND EXISTS(SELECT 1 FROM sys_messages m WHERE m.chat_id=c.chat_id "
            + "AND m.id=#{through}) LIMIT 1 ON DUPLICATE KEY UPDATE "
            + "pending_message_id=IF(sys_chat_memory_cursor.user_id=VALUES(user_id),"
            + "GREATEST(sys_chat_memory_cursor.pending_message_id,VALUES(pending_message_id)),"
            + "sys_chat_memory_cursor.pending_message_id)")
    int markPending(@Param("userId") String userId, @Param("chatId") String chatId, @Param("through") long through);

    @Select("SELECT chat_id,user_id,processed_message_id,pending_message_id,revision FROM sys_chat_memory_cursor "
            + "WHERE pending_message_id > processed_message_id ORDER BY pending_message_id ASC LIMIT #{limit}")
    List<ChatMemoryCursor> pending(@Param("limit") int limit);

    @Insert("INSERT IGNORE INTO sys_chat_memory_cursor(chat_id,user_id,processed_message_id,revision) "
            + "SELECT chat_id,user_id,0,0 FROM sys_chat WHERE chat_id=#{chatId} AND user_id=#{userId} LIMIT 1")
    int initialize(@Param("userId") String userId, @Param("chatId") String chatId);

    @Update("UPDATE sys_chat_memory_cursor SET processed_message_id=#{nextCursor}, revision=revision+1 "
            + "WHERE chat_id=#{chatId} AND user_id=#{userId} AND processed_message_id=#{expectedCursor} "
            + "AND revision=#{expectedRevision}")
    int advance(@Param("userId") String userId, @Param("chatId") String chatId,
            @Param("expectedCursor") long expectedCursor, @Param("expectedRevision") long expectedRevision,
            @Param("nextCursor") long nextCursor);

    @Update("UPDATE sys_chat_memory_cursor SET processed_message_id=0, pending_message_id=0, "
            + "revision=revision+1 WHERE chat_id=#{chatId}")
    int invalidate(@Param("chatId") String chatId);
}
