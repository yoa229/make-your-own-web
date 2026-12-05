package com.loom.agent.model;

import com.baomidou.mybatisplus.annotation.FieldStrategy;
import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import com.loom.common.repository.CommaListTypeHandler;
import com.loom.common.repository.Identifiable;
import com.loom.common.repository.InstantTypeHandler;
import com.loom.common.util.Timestamps;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

/**
 * 引擎（harness）定义。落地在 {@code engines} 表。
 *
 * <p>引擎只声明<b>它支持哪些协议</b>，不再维护"可用模型白名单"。
 * 只要模型声明的协议和引擎支持的协议有交集，这个组合就成立 —— 兼容性是<b>推导</b>出来的，
 * 不是配置出来的。这样新增一个 OpenAI 协议的模型，所有支持 OpenAI 协议的引擎立刻都能用。
 *
 * <p>新增一个引擎 = 加一条目录记录 + 注册一个 {@link com.loom.agent.adapter.AgentAdapter} 实现。
 *
 * <h3>列映射</h3>
 * {@code protocols} / {@code capabilities} 在库里是逗号分隔的 {@code VARCHAR}
 * （{@code "OPENAI,ANTHROPIC"}），由 {@link CommaListTypeHandler} 与 {@code List<String>} 互转。
 * {@code autoResultMap = true} 是必须的：只声明 {@code @TableField(typeHandler = ...)}
 * 的话它只对 insert/update 生效，SELECT 读出来的就是裸字符串。
 *
 * <p>管理端允许把 {@code vendor/version/description} 清空（前端传空串 → null），
 * 而 {@code updateById} 默认忽略 null 字段，所以这三列显式声明 {@link FieldStrategy#ALWAYS}，
 * 否则"清空"写不进库。
 */
@Data
@NoArgsConstructor
@TableName(value = "engines", autoResultMap = true)
public class AgentDef implements Identifiable {

    /** 直接调模型 API 的引擎（{@code LlmAgentAdapter}） */
    public static final String KIND_LLM = "llm";

    /** 启动外部 harness 进程的引擎（{@code CliAgentAdapter}） */
    public static final String KIND_CLI = "cli";

    /** 业务主键，例如 {@code dsh}；由管理员或种子提供，不用数据库自增 */
    @TableId(type = IdType.INPUT)
    private String id;

    private String name;

    /** 提供方，例如 Anthropic / DeepSeek；可为空 */
    @TableField(updateStrategy = FieldStrategy.ALWAYS)
    private String vendor;

    /** 可为空 */
    @TableField(updateStrategy = FieldStrategy.ALWAYS)
    private String version;

    /** 可为空 */
    @TableField(updateStrategy = FieldStrategy.ALWAYS)
    private String description;

    /** 界面上的强调色 */
    private String accent = "#C9F06B";

    /**
     * 支持的协议，取值 OPENAI / ANTHROPIC。
     *
     * <p>一个引擎可以同时支持多种协议（例如自带 OpenAI 兼容层的 harness）。
     * 与模型的 {@code protocol} 求交集，非空即兼容。
     */
    @TableField(typeHandler = CommaListTypeHandler.class)
    private List<String> protocols = new ArrayList<>();

    /** 能力标签：long_task / tools / vision */
    @TableField(typeHandler = CommaListTypeHandler.class)
    private List<String> capabilities = new ArrayList<>();

    /**
     * 引擎类型 —— 决定用哪个 {@link com.loom.agent.adapter.AgentAdapter}。
     *
     * <ul>
     *   <li>{@link #KIND_LLM}：平台自己拼提示词、直接调模型 HTTP API（{@code LlmAgentAdapter}）；</li>
     *   <li>{@link #KIND_CLI}：起一个外部 harness 进程，由它自己读写站点目录（{@code CliAgentAdapter}）。</li>
     * </ul>
     *
     * <p>这一列不是"协议标识"的同义词：{@code protocols} 决定<b>能不能</b>配某个模型，
     * {@code kind} 决定<b>怎么执行</b>。两者必须分开，否则"DSH 是 OpenAI 协议"
     * 这件事会被误解成"DSH 是直接调 API 的"。
     */
    private String kind = KIND_LLM;

    /**
     * harness 启动命令（仅 {@link #KIND_CLI}）。
     *
     * <p><b>只由管理员配置</b>：它从来不是用户输入的一部分，也不会被 shell 解释
     * （见 {@code CliAgentAdapter} 的进程装配）。命令里可以写 {@code {prompt}} 占位符，
     * 表示"把提示词作为单独一个参数传进去"；不写则提示词走 stdin。
     */
    @TableField(updateStrategy = FieldStrategy.ALWAYS)
    private String command;

    private boolean enabled = true;

    /** 目录展示顺序，小的在前；内置种子按声明顺序给 0,1,2… */
    private int sortOrder;

    @TableField(typeHandler = InstantTypeHandler.class)
    private Instant createdAt = Timestamps.now();

    @TableField(typeHandler = InstantTypeHandler.class)
    private Instant updatedAt = Timestamps.now();
}
