package com.loom.agent.model;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import com.baomidou.mybatisplus.extension.handlers.JacksonTypeHandler;
import com.loom.common.repository.Identifiable;
import com.loom.common.repository.InstantTypeHandler;
import com.loom.common.util.Timestamps;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

/**
 * 一条会话消息。落地在 {@code messages} 表。
 *
 * <p>消息是唯一高频、无上限增长的集合，所以单独一张表、按 {@code session_id} 建索引，
 * 会话内的顺序由 {@link #seq} 保证（唯一键 {@code (session_id, seq)}）。
 *
 * <h3>事件列表怎么存</h3>
 * {@link #events} 是 {@code List<ToolEvent>}，列 {@code events} 是 {@code TEXT}，
 * 用 MyBatis-Plus 的 {@link JacksonTypeHandler} 存 JSON 字符串。
 * 两个前提缺一不可：
 * <ol>
 *   <li>{@code @TableName(autoResultMap = true)} —— 否则 handler 只作用于写入，
 *       SELECT 回来的是裸字符串；</li>
 *   <li>handler 由 MP 连同<b>字段的泛型</b>一起实例化 —— 所以读回来是真正的
 *       {@code List<ToolEvent>}，不是 {@code List<LinkedHashMap>}。</li>
 * </ol>
 */
@Data
@NoArgsConstructor
@TableName(value = "messages", autoResultMap = true)
public class ChatMessage implements Identifiable {

    public static final String ROLE_USER = "user";
    public static final String ROLE_ASSISTANT = "assistant";

    @TableId(type = IdType.INPUT)
    private String id;

    private String sessionId;

    /** 会话内自增序号，用于稳定排序，从 1 开始 */
    private int seq;

    /** user / assistant */
    private String role;

    /** {@code LONGTEXT} */
    private String content = "";

    /** 工具调用卡片，落库是 JSON 数组 */
    @TableField(typeHandler = JacksonTypeHandler.class)
    private List<ToolEvent> events = new ArrayList<>();

    @TableField(typeHandler = InstantTypeHandler.class)
    private Instant createdAt = Timestamps.now();
}
