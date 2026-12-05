package com.loom.site.model;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import com.loom.common.repository.Identifiable;
import com.loom.common.repository.InstantTypeHandler;
import com.loom.common.util.Timestamps;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.Instant;

/**
 * 站点气质分类。落地在 {@code categories} 表。
 *
 * <p>它原本是一个 Java 枚举。改成表之后，<b>分类是数据而不是代码</b>：
 * 平台内置若干（{@link #builtin} 为真、{@link #ownerId} 为 {@code NULL}），
 * 用户也可以自己建（{@link #ownerId} 非空）。
 *
 * <p>站点记录里存的是 {@link #label} 这个中文串（历史数据如此），所以改名要谨慎：
 * 既有站点不会自动跟着改。
 *
 * <p>本轮只做<b>映射与读取</b>：分类的增删改下一轮再做。
 */
@Data
@NoArgsConstructor
@TableName(value = "categories", autoResultMap = true)
public class SiteCategory implements Identifiable {

    @TableId(type = IdType.INPUT)
    private String id;

    /** 展示名，例如「生活方式」 */
    private String label;

    /** 排序，小的在前 */
    private int sortOrder;

    /** 是否平台内置 */
    private boolean builtin;

    /** {@code NULL} = 公共分类；非空 = 该用户私有 */
    private String ownerId;

    @TableField(typeHandler = InstantTypeHandler.class)
    private Instant createdAt = Timestamps.now();
}
