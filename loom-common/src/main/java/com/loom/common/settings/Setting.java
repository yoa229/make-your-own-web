package com.loom.common.settings;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import com.loom.common.repository.InstantTypeHandler;
import com.loom.common.util.Timestamps;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.Instant;

/**
 * 一项可调业务参数。落地在 {@code app_settings} 表。
 *
 * <p>一行 = 一个键。<b>没有 {@code id} 列</b>：键本身就是主键（{@code setting_key}），
 * 因为它天生唯一、可读，也不需要业务前缀。所以本类不实现
 * {@link com.loom.common.repository.Identifiable}。
 *
 * <p>{@link #value} 一律存字符串，解析方式由 {@link #valueType} 决定（见 {@link SettingType}）。
 * 字符串列名与字段名不一致（{@code setting_value} vs {@code value}），所以每个字段都显式标注
 * {@code @TableField}，不依赖驼峰推导 —— 顺带避开 {@code value} 这个 MySQL 关键字。
 *
 * <p>键名/默认值/说明的唯一来源是 {@link AppSetting}；本类只是它的持久化形态，
 * <b>不要</b>在这里另写一份默认值。
 */
@Data
@NoArgsConstructor
@TableName(value = "app_settings", autoResultMap = true)
public class Setting {

    /** 键，取值见 {@link AppSetting#key()} */
    @TableId(value = "setting_key", type = IdType.INPUT)
    private String key;

    /** 值（字符串形态）；读的时候按 {@link #valueType} 解析 */
    @TableField("setting_value")
    private String value;

    /** {@code INT / LONG / BOOLEAN / STRING} */
    @TableField("value_type")
    private String valueType;

    /** 给管理员看的说明 */
    @TableField("description")
    private String description;

    /** 最近一次更新时间；补种时等于写入时间 */
    @TableField(value = "updated_at", typeHandler = InstantTypeHandler.class)
    private Instant updatedAt = Timestamps.now();
}
