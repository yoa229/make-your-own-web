package com.loom.agent.repository;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.loom.agent.model.ModelUsage;
import org.apache.ibatis.annotations.Mapper;

/**
 * {@code model_usage} 表的 Mapper。
 *
 * <p>和其它 Mapper 一样是空接口：查询写在 {@code ModelUsageService} 里
 * （{@code LambdaQueryWrapper} / {@code LambdaUpdateWrapper}），没有 Repository 层。
 */
@Mapper
public interface ModelUsageMapper extends BaseMapper<ModelUsage> {
}
