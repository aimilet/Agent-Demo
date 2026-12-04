/** 偏好映射：只允许较新来源替换旧值，删除标记保留以阻止旧任务复活偏好。 */
package com.fancy.taxiagent.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.fancy.taxiagent.domain.entity.UserPreference;
import org.apache.ibatis.annotations.*;

@Mapper
public interface UserPreferenceMapper extends BaseMapper<UserPreference> {
    @Insert("""
            INSERT INTO sys_user_preference(user_id, preference_key, preference_value, source_chat_id,
                source_message_id, source_quote, is_deleted)
            VALUES(#{userId}, #{preferenceKey}, #{preferenceValue}, #{sourceChatId},
                #{sourceMessageId}, #{sourceQuote}, #{deleted})
            ON DUPLICATE KEY UPDATE
                preference_value=IF(source_message_id<VALUES(source_message_id),VALUES(preference_value),preference_value),
                source_chat_id=IF(source_message_id<VALUES(source_message_id),VALUES(source_chat_id),source_chat_id),
                source_quote=IF(source_message_id<VALUES(source_message_id),VALUES(source_quote),source_quote),
                is_deleted=IF(source_message_id<VALUES(source_message_id),VALUES(is_deleted),is_deleted),
                updated_at=IF(source_message_id<VALUES(source_message_id),CURRENT_TIMESTAMP,updated_at),
                source_message_id=GREATEST(source_message_id,VALUES(source_message_id))
            """)
    int upsertNewer(UserPreference preference);
}
