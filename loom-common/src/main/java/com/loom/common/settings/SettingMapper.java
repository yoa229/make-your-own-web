package com.loom.common.settings;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import org.apache.ibatis.annotations.Mapper;

/**
 * {@code app_settings} 表的 MyBatis-Plus Mapper。
 *
 * <p>表很小（个位数行），查询全部写在 {@link SettingsService} 里，这里只留空接口。
 * 生产环境的 {@code LoomApplication} 在 {@code com.loom} 包下，MP 的自动扫描能扫到它；
 * 单模块测试的启动类扫描范围小，要显式把本包加进 {@code @MapperScan}。
 */
@Mapper
public interface SettingMapper extends BaseMapper<Setting> {
}
