/** 会话业务记录：维护聊天归属和人工关闭状态，订单任务完成不会调用会话关闭。 */
package com.fancy.taxiagent.service.base;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.fancy.taxiagent.constant.RedisKeyConstants;
import com.fancy.taxiagent.domain.entity.Chat;
import com.fancy.taxiagent.domain.vo.RestoreChatVO;
import com.fancy.taxiagent.mapper.ChatMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;

@Service
@Slf4j
@RequiredArgsConstructor
public class ChatInfoService {
    private final ChatMapper chatMapper;
    private final StringRedisTemplate stringRedisTemplate;

    /** 执行者事务内仅在会话尚未建立时初始化，空历史不能作为重复创建的依据。 */
    public void ensureChat(String userId, String chatId, String title) {
        var rows = chatMapper.selectList(new LambdaQueryWrapper<Chat>().eq(Chat::getChatId, chatId).last("limit 2"));
        if (rows.isEmpty()) insertChat(userId, chatId, title);
        else if (rows.size() != 1 || !Long.valueOf(userId).equals(rows.getFirst().getUserId()))
            throw new IllegalArgumentException("会话归属非法");
    }

    public Integer insertChat(String userId, String chatId, String title){
        Chat newChat = Chat.builder()
                .chatId(chatId)
                .userId(Long.valueOf(userId))
                .title(title)
                .locked(false)
                .createdAt(LocalDateTime.now())
                .updatedAt(LocalDateTime.now())
                .build();
        return chatMapper.insert(newChat);
    }

    public void lockChat(String chatId){
        LambdaUpdateWrapper<Chat> updateWrapper = new LambdaUpdateWrapper<Chat>()
                .eq(Chat::getChatId, chatId)
                .set(Chat::getLocked, true);
        chatMapper.update(null, updateWrapper);
    }

    public boolean checkLock(String chatId){
        LambdaQueryWrapper<Chat> queryWrapper = new LambdaQueryWrapper<Chat>()
                .eq(Chat::getChatId, chatId)
                .eq(Chat::getLocked, true);
        return chatMapper.selectOne(queryWrapper) != null;
    }

    public void updateChatTime(String chatId){
        LambdaUpdateWrapper<Chat> updateWrapper = new LambdaUpdateWrapper<Chat>()
                .eq(Chat::getChatId, chatId)
                .set(Chat::getUpdatedAt, LocalDateTime.now());
        chatMapper.update(null, updateWrapper);
    }

    public void unlockChat(String chatId){
        LambdaUpdateWrapper<Chat> updateWrapper = new LambdaUpdateWrapper<Chat>()
                .eq(Chat::getChatId, chatId)
                .set(Chat::getLocked, false);
        chatMapper.update(null, updateWrapper);
    }

    public RestoreChatVO restoreChat(String chatId) {
        //chatInfoService将指定chatId设置为lock:false
        //该chatId对应的redisinfokey有效期设为-1 lock:false
        //返回该UUID和对话记录。
        if (chatId == null || chatId.isBlank()) {
            return null;
        }
        unlockChat(chatId);
        String chatInfoKey = RedisKeyConstants.chatInfoKey(chatId);
        stringRedisTemplate.opsForHash().put(chatInfoKey, "locked", "false");
        stringRedisTemplate.persist(chatInfoKey);

        return new RestoreChatVO(chatId, null, null);
    }
}
