package com.loom.user.repository;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.loom.user.model.User;
import org.apache.ibatis.annotations.Mapper;

/**
 * {@code users} 表的 MyBatis-Plus Mapper。
 *
 * <p>只声明 {@code @Mapper} 就够了，不需要 {@code @MapperScan}：
 * {@code LoomApplication} 在 {@code com.loom} 包下，MyBatis-Plus 的自动扫描
 * （{@code AutoConfiguredMapperScannerRegistrar}）会扫描这个包，
 * 把所有 {@code @Mapper} 接口注册成 Bean。
 *
 * <p>约定：<b>SQL 不写在 Service 里</b>。基类只提供按 id 的增删改查，
 * 业务查询一律在仓储里用 {@code LambdaQueryWrapper} 显式表达。
 */
@Mapper
public interface UserMapper extends BaseMapper<User> {
}
