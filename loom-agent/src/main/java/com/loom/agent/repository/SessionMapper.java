package com.loom.agent.repository;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.loom.agent.model.ChatSession;
import org.apache.ibatis.annotations.Mapper;

/**
 * {@code sessions} 表的 MyBatis-Plus Mapper。
 *
 * <p>见 {@link EngineMapper} 关于 {@code @Mapper} 与自动扫描的说明。
 */
@Mapper
public interface SessionMapper extends BaseMapper<ChatSession> {
}
