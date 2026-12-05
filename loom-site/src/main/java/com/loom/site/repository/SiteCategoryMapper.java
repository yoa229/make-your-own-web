package com.loom.site.repository;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.loom.site.model.SiteCategory;
import org.apache.ibatis.annotations.Mapper;

/**
 * {@code categories} 表的 MyBatis-Plus Mapper。
 *
 * <p>它<b>就是</b>持久层的全部：没有 Repository 层，查询直接写在
 * {@link com.loom.site.service.CategoryService} 里。
 *
 * <p>见 {@link SiteMapper} 关于 {@code @Mapper} 与自动扫描的说明。
 */
@Mapper
public interface SiteCategoryMapper extends BaseMapper<SiteCategory> {
}
