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
import java.util.Locale;

/**
 * 模型定义。落地在 {@code models} 表。
 *
 * <h3>一个模型条目 = 自包含的配置单元</h3>
 * 名字 + {@link #protocols 协议} + {@link #baseUrl} + {@link #apiKeyCipher Key} + 属性。
 * 平台模型与用户自建模型<b>完全同构</b>，唯一的区别是 {@link #category}：
 * <ul>
 *   <li>{@code category='system'} → 平台模型：所有人可见，只有管理员能改，平台出 Key；
 *       {@link #ownerId} 记<b>创建它的管理员 id</b>（不再是 NULL）；</li>
 *   <li>{@code category='user'} → 用户自建模型：只有 {@link #ownerId} 本人可见可用，
 *       自己填 base_url 与 Key。</li>
 * </ul>
 * <b>不要用 {@code owner_id IS NULL} 判断平台模型</b> —— 那是旧语义。
 * 调模型时不再"按供应商去别的地方找 Key"——Key 就在这一行里。
 *
 * <h3>协议可以有多个</h3>
 * DeepSeek 同时支持 OpenAI 与 Anthropic 两种协议，所以模型声明的是<b>协议列表</b>
 * （库里是逗号分隔的 {@code VARCHAR}，由 {@link CommaListTypeHandler} 与
 * {@code List<String>} 互转，因此 {@code autoResultMap = true} 是必须的）。
 * 与引擎的 {@code protocols} 求交集非空即兼容；真正发请求时用哪个协议，由
 * {@code CatalogService#resolveProtocol} 按「引擎声明顺序优先」取交集的第一个。
 *
 * <p>{@link #provider} 退化成<b>展示与 base_url 兜底</b>用的标签，不再决定去哪查 Key。
 *
 * <p>{@code api_key_cipher} 是密文，<b>任何对外 DTO 都不得包含它</b>：
 * 对外只暴露 {@code hasApiKey} 这个布尔值。
 */
@Data
@NoArgsConstructor
@TableName(value = "models", autoResultMap = true)
public class ModelDef implements Identifiable {

    /** 平台模型：所有人可见，只有管理员能改，消耗平台免费额度 */
    public static final String CATEGORY_SYSTEM = "system";

    /** 用户自建模型：只有主人可见，自己出 Key，不受平台额度限制 */
    public static final String CATEGORY_USER = "user";

    /** 模型 id 必须是上游 API 认的名字（写错会被 400 拒绝） */
    @TableId(type = IdType.INPUT)
    private String id;

    /**
     * 归属人。平台模型写<b>创建它的管理员 id</b>（不再是 NULL），用户模型写该用户 id。
     * <p>它能被清空（{@link FieldStrategy#ALWAYS}）：迁移/修复时要把"没有归属人"的状态表达出来。
     */
    @TableField(updateStrategy = FieldStrategy.ALWAYS)
    private String ownerId;

    /**
     * 归属类别，只有两个取值：{@link #CATEGORY_SYSTEM} / {@link #CATEGORY_USER}。
     * <p>这是判断"平台模型"的<b>唯一依据</b>（见 {@link #isPlatform()}）。
     * 库里是 {@code NOT NULL DEFAULT 'system'}，所以旧数据迁移后自然是平台模型。
     */
    private String category = CATEGORY_SYSTEM;

    private String name;

    /** 供应商标签（展示 + base_url 兜底用）；不再决定去哪查 API Key */
    @TableField(updateStrategy = FieldStrategy.ALWAYS)
    private String provider;

    /**
     * 支持的协议，取值 OPENAI / ANTHROPIC，可多个。
     * <p>与引擎的 {@code protocols} 求交集，非空即兼容。
     */
    @TableField(typeHandler = CommaListTypeHandler.class)
    private List<String> protocols = new ArrayList<>();

    /** API 根地址，例如 {@code https://api.deepseek.com}；为空时按 provider 取内置默认值 */
    @TableField(updateStrategy = FieldStrategy.ALWAYS)
    private String baseUrl;

    /**
     * API Key 的 AES-256-GCM 密文；{@code NULL} 表示还没配 Key。
     * <p>明文只在真正发起请求前由 {@code KeyRouter} 解出来，用完即弃，不落日志、不进响应。
     */
    @TableField(updateStrategy = FieldStrategy.ALWAYS)
    private String apiKeyCipher;

    /**
     * 上下文窗口（token 数）。{@code null} 表示未填写 —— 由管理员按官方文档填，
     * 不猜、不编。
     * <p>"0 表示清空"要靠 {@link FieldStrategy#ALWAYS}：默认策略下 {@code updateById}
     * 会跳过 null 字段，清空动作就丢了。
     */
    @TableField(updateStrategy = FieldStrategy.ALWAYS)
    private Integer contextWindow;

    /**
     * 单次最大输出 token 数；为 null 时用设置项 {@code model.max-output-tokens}
     * （{@code app_settings} 表，默认 65536）。<b>这一列填了就以它为准</b>。
     */
    @TableField(updateStrategy = FieldStrategy.ALWAYS)
    private Integer maxOutputTokens;

    private boolean supportsVision;

    /** 可为空 */
    @TableField(updateStrategy = FieldStrategy.ALWAYS)
    private String note;

    private boolean enabled = true;

    /** 目录展示顺序，小的在前；内置种子按声明顺序给 0,1,2… */
    private int sortOrder;

    @TableField(typeHandler = InstantTypeHandler.class)
    private Instant createdAt = Timestamps.now();

    @TableField(typeHandler = InstantTypeHandler.class)
    private Instant updatedAt = Timestamps.now();

    /** 上下文窗口的人读写法，例如 200000 → "200K"、1000000 → "1M"。派生方法，不是列 */
    public String contextWindowLabel() {
        return label(contextWindow);
    }

    /**
     * 上下文窗口的人读写法。
     *
     * <h3>规则</h3>
     * <ol>
     *   <li>{@code null} / 非正数 → {@code null}（"未填写"，不编一个 0 出来）；</li>
     *   <li>{@code >= 1_000_000} → M，最多 1 位小数，整数不带 {@code .0}
     *       （{@code 1000000 → "1M"}、{@code 1500000 → "1.5M"}）；</li>
     *   <li>{@code >= 1000} → K，同样最多 1 位小数（{@code 200000 → "200K"}、
     *       {@code 128000 → "128K"}）；四舍五入后会变成 {@code 1000K} 的值直接进位成 M，
     *       所以本方法<b>永远不会</b>输出 {@code "1000K"}；</li>
     *   <li>其余原样输出数字（{@code 500 → "500"}）。</li>
     * </ol>
     *
     * <h3>1048576 为什么显示成 "1M"</h3>
     * 它是"正好 1MiB"的常见填法（{@code 1024 × 1024}），按本规则 {@code 1048576 / 1e6 = 1.048576}，
     * 保留 1 位小数后就是 {@code 1M}。不显示成 {@code 1024K}（那是旧的坏味道，
     * 而且 K 与 M 混用会让人以为它比 1M 大），也不显示成 {@code 1.05M}
     * （超过"最多 1 位小数"的约定，且给人"精确到两位"的错觉）。
     *
     * @param contextWindow 窗口大小（token）；可空
     */
    public static String label(Integer contextWindow) {
        if (contextWindow == null || contextWindow <= 0) {
            return null;
        }
        int value = contextWindow;
        if (value >= MILLION) {
            return scaled(value, MILLION) + "M";
        }
        if (value >= THOUSAND) {
            // 999_9xx 四舍五入成 1M 了，别再写成 "1000K"
            if (value >= MILLION - MILLION_ROUNDING_SLACK) {
                return scaled(value, MILLION) + "M";
            }
            return scaled(value, THOUSAND) + "K";
        }
        return String.valueOf(value);
    }

    private static final int THOUSAND = 1_000;
    private static final int MILLION = 1_000_000;

    /** 保留 1 位小数时，"刚好会被进位到 1000K"的那一段宽度（K 的 0.05） */
    private static final int MILLION_ROUNDING_SLACK = 50;

    /** value / unit，保留 1 位小数；整数不带小数（1.0 → "1"，1.5 → "1.5"） */
    private static String scaled(int value, int unit) {
        long tenths = Math.round(value * 10.0 / unit);
        if (tenths % 10 == 0) {
            return Long.toString(tenths / 10);
        }
        return (tenths / 10) + "." + (tenths % 10);
    }

    /** 是否已经配了 Key（只回这个布尔值，永远不回显密文/明文） */
    public boolean hasApiKey() {
        return apiKeyCipher != null && !apiKeyCipher.isBlank();
    }

    /**
     * 是不是平台模型（管理员维护、平台出 Key、消耗平台免费额度）。
     * <p>判 {@link #category}，<b>不判</b> {@code ownerId}：平台模型的 owner 是管理员，
     * 从来不为空。库里这一列 {@code NOT NULL DEFAULT 'system'}，因此只有显式
     * {@code 'user'} 才算用户模型 —— 任何异常值都按平台模型处理（宁可少暴露，不肯多暴露）。
     */
    public boolean isPlatform() {
        return !CATEGORY_USER.equalsIgnoreCase(category);
    }

    /** 写入前归一化，只接受 system / user 两个取值 */
    public void setCategory(String category) {
        this.category = category == null || category.isBlank()
                ? CATEGORY_SYSTEM : category.trim().toLowerCase(Locale.ROOT);
    }
}
