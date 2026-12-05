package com.loom.agent.model;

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
 * 一次对话（会话）。落地在 {@code sessions} 表。
 *
 * <p>会话是产品的核心交互单元：它绑定到一个站点，记录用哪个 Agent / 哪个模型、
 * 系统提示词、累计用量，并作为运行的互斥凭据（{@code RUNNING} 时拒绝新运行）。
 *
 * <p>{@code status} 是枚举，MyBatis-Plus 默认按 {@code Enum.name()} 存成 VARCHAR，
 * 与库里的 {@code 'IDLE' / 'RUNNING' / ...} 一致。
 */
@Data
@NoArgsConstructor
@TableName(value = "sessions", autoResultMap = true)
public class ChatSession implements Identifiable {

    @TableId(type = IdType.INPUT)
    private String id;

    private String siteId;

    private String ownerId;

    private String title;

    /** 引擎 id */
    private String agentId;

    /** 模型 id */
    private String modelId;

    /** {@code TEXT}，为空时存空串 */
    private String systemPrompt = "";

    private RunStatus status = RunStatus.IDLE;

    /** 累计 token（真实接入后由模型客户端回报） */
    private int tokens = 0;

    /** 上下文占用百分比 0-96 */
    private int contextUsed = 0;

    @TableField(typeHandler = InstantTypeHandler.class)
    private Instant createdAt = Timestamps.now();

    @TableField(typeHandler = InstantTypeHandler.class)
    private Instant updatedAt = Timestamps.now();
}
