package com.loom.agent.model;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import com.loom.common.repository.Identifiable;
import com.loom.common.repository.InstantTypeHandler;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.Instant;

/**
 * 一个用户在一个模型上的累计 token 用量。落地在 {@code model_usage} 表。
 *
 * <h3>为什么按"用户 + 模型"记账</h3>
 * 平台的免费额度是"给每个用户在每个<b>平台模型</b>上的"，
 * 所以主键之外还需要唯一键 {@code (user_id, model_id)}：一行 = 一个额度账本。
 *
 * <h3>额度只算平台模型</h3>
 * 用户自建的模型（{@code category='user'}）用的是用户自己的 Key、自己的钱，
 * 不消耗平台额度：用量照样记（给"我的用量"看），但校验时跳过。
 *
 * <h3>只增不减</h3>
 * {@link #tokensUsed} 由 {@code UPDATE ... SET tokens_used = tokens_used + ?} 原子累加，
 * 不做"读出来加一再写回去" —— 后者在并发下会丢计数。这里没有"重置"接口：
 * 额度清零属于运维动作，应该在库里做，而不是在产品里给一个按钮。
 *
 * <p>{@code createdAt} 刻意<b>不给默认值</b>：这个实体也被当成"局部更新补丁"用
 * （只填 {@code lastUsedAt} / {@code updatedAt} 去执行一次 UPDATE），
 * 有默认值的话补丁会把 {@code created_at} 一起改掉。
 */
@Data
@NoArgsConstructor
@TableName(value = "model_usage", autoResultMap = true)
public class ModelUsage implements Identifiable {

    @TableId(type = IdType.INPUT)
    private String id;

    /** 记账的用户 */
    private String userId;

    /** 记账的模型 */
    private String modelId;

    /**
     * 累计消耗 token（库里是 {@code BIGINT NOT NULL DEFAULT 0}）。
     *
     * <p>这里用包装类型 {@code Long} 而不是 {@code long}：本实体也被当成"局部更新补丁"用，
     * 补丁里只有 {@code lastUsedAt} / {@code updatedAt} 有值，
     * 自增走的是 {@code SET tokens_used = tokens_used + ?}。
     * 如果它是原始类型，补丁会自带 {@code tokens_used = 0}，把累加结果冲掉。
     */
    private Long tokensUsed;

    /** 最近一次消耗的时间；从未用过时为 NULL */
    @TableField(typeHandler = InstantTypeHandler.class)
    private Instant lastUsedAt;

    @TableField(typeHandler = InstantTypeHandler.class)
    private Instant createdAt;

    @TableField(typeHandler = InstantTypeHandler.class)
    private Instant updatedAt;
}
