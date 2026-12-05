package com.loom.agent.repository;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.loom.agent.model.AgentDef;
import org.apache.ibatis.annotations.Mapper;

/**
 * {@code engines} 表的 MyBatis-Plus Mapper。
 *
 * <p>它<b>就是</b>持久层的全部：没有 Repository 层，查询直接写在
 * {@link com.loom.agent.service.CatalogService} 里。
 *
 * <p>{@code @Mapper} 是必须的：{@code LoomApplication} 在 {@code com.loom} 包下，
 * MyBatis-Plus 的自动扫描按 {@code @SpringBootApplication} 所在包找 {@code @Mapper} 接口。
 */
@Mapper
public interface EngineMapper extends BaseMapper<AgentDef> {
}
