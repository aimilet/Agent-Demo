/** 任务摘要映射：按任务独立推进游标，保留会话列供历史清空时统一失效。 */
package com.fancy.taxiagent.mapper;

import com.fancy.taxiagent.domain.entity.ChatContextSnapshot;
import org.apache.ibatis.annotations.*;
import java.util.List;

@Mapper
public interface TaskContextSnapshotMapper {
    /** 清空先取得邮箱所有者行，避免任务绑定/创建与历史清空形成反向等待。 */
    @Select("SELECT chat_id FROM sys_chat_mailbox WHERE chat_id=#{chatId} FOR UPDATE")
    String lockMailboxForClear(@Param("chatId") String chatId);
    /** 取得邮箱所有者后锁任务行，再取得聊天批次锁，与检查点保持相同顺序。 */
    @Select("SELECT task_id FROM sys_chat_task WHERE chat_id=#{chatId} ORDER BY task_id FOR UPDATE")
    List<String> lockTasksForClear(@Param("chatId") String chatId);

    /** 任务与会话绑定来自服务端，不允许跨任务读取摘要。 */
    @Select("SELECT task_id,chat_id,covered_message_id,summary_json,revision,updated_at FROM sys_chat_task_context_snapshot WHERE task_id=#{taskId}")
    ChatContextSnapshot load(@Param("taskId") String taskId);
    /** 初始化不会覆盖已有任务摘要。 */
    @Insert("INSERT IGNORE INTO sys_chat_task_context_snapshot(task_id,chat_id,covered_message_id,summary_json,revision) VALUES(#{taskId},#{chatId},0,'',0)")
    int initialize(@Param("taskId") String taskId, @Param("chatId") String chatId);
    /** 同时匹配摘要版本及游标，旧模型整理不能覆盖新的任务视图。 */
    @Update("UPDATE sys_chat_task_context_snapshot SET covered_message_id=#{next},summary_json=#{summary},revision=revision+1 WHERE task_id=#{taskId} AND covered_message_id=#{cursor} AND revision=#{revision}")
    int advance(@Param("taskId") String taskId, @Param("cursor") long cursor, @Param("revision") long revision,
            @Param("next") long next, @Param("summary") String summary);
    /** 清空聊天时递增任务摘要版本，禁止正在整理的旧结果恢复历史。 */
    @Update("UPDATE sys_chat_task_context_snapshot SET covered_message_id=0,summary_json='',revision=revision+1 WHERE chat_id=#{chatId}")
    int invalidate(@Param("chatId") String chatId);
}
