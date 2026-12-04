/** 快照映射：初始化不会覆盖已有摘要，版本和覆盖游标同时匹配才允许推进。 */
package com.fancy.taxiagent.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.fancy.taxiagent.domain.entity.ChatContextSnapshot;
import org.apache.ibatis.annotations.*;

@Mapper
public interface ChatContextSnapshotMapper extends BaseMapper<ChatContextSnapshot> {
    @Insert("INSERT IGNORE INTO sys_chat_context_snapshot(chat_id, covered_message_id, summary_json, revision) "
            + "VALUES(#{chatId}, 0, '', 0)")
    int initialize(@Param("chatId") String chatId);

    @Update("UPDATE sys_chat_context_snapshot SET covered_message_id=#{nextCursor}, summary_json=#{summary}, "
            + "revision=revision+1, updated_at=CURRENT_TIMESTAMP "
            + "WHERE chat_id=#{chatId} AND covered_message_id=#{expectedCursor} AND revision=#{expectedRevision}")
    int advance(@Param("chatId") String chatId, @Param("expectedCursor") long expectedCursor,
            @Param("expectedRevision") long expectedRevision, @Param("nextCursor") long nextCursor,
            @Param("summary") String summary);

    @Update("UPDATE sys_chat_context_snapshot SET covered_message_id=0, summary_json='', revision=revision+1, "
            + "updated_at=CURRENT_TIMESTAMP WHERE chat_id=#{chatId}")
    int invalidate(@Param("chatId") String chatId);
}
