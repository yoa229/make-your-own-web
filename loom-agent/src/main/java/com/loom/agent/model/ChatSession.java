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

    /**
     * 上下文占用：<b>最近一次模型调用实际消耗的 token 数</b>（输入 + 输出）。
     *
     * <p>不是百分比、也不是累计值 —— 它就是"这一次模型看到 + 产生的全部内容"。
     * 前端拿它和当前模型的 {@code context_window} 相除得到占用率
     * （模型没填窗口时只显示绝对值）。
     *
     * <p>与 {@link #tokens} 是<b>两个不同的量</b>：{@code tokens} 是"这个会话一共花了多少"
     * （额度账本），这里回答的是"这一次调用把上下文占到了多满"。
     */
    private int contextUsed = 0;

    @TableField(typeHandler = InstantTypeHandler.class)
    private Instant createdAt = Timestamps.now();

    @TableField(typeHandler = InstantTypeHandler.class)
    private Instant updatedAt = Timestamps.now();
}
