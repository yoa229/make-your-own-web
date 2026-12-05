package com.loom.agent.repository;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.loom.agent.model.ChatMessage;
import org.apache.ibatis.annotations.Mapper;

/**
 * {@code messages} 表的 MyBatis-Plus Mapper。
 *
 * <p>取代了迁移前"每个会话一个 JSON 文件"的 {@code MessageStore}：
 * 会话内的顺序由 {@code seq} 列保证，不再靠文件里的数组物理顺序。
 */
@Mapper
public interface MessageMapper extends BaseMapper<ChatMessage> {
}
