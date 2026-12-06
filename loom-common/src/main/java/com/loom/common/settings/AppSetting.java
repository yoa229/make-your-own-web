package com.loom.common.settings;

import com.loom.common.api.BizException;
import com.loom.common.api.ErrorCode;

import java.util.List;
import java.util.Locale;
import java.util.Optional;

/**
 * 可调业务参数清单 —— <b>唯一的一份定义</b>：键名、类型、默认值、说明都写在这里。
 *
 * <h3>为什么是数据库而不是 yml</h3>
 * 这些都是"业务参数"（额度、超时、上限），管理员应该能在后台改，改完立刻生效，
 * 不需要改配置文件 + 重启。所以它们落在 {@code app_settings} 表，本枚举只提供
 * <b>首次启动的种子</b>与<b>后台展示用的默认值/说明</b>。
 *
 * <h3>什么<b>不</b>进这张表</h3>
 * 密钥与部署位置类的配置继续留在 {@code application.yml}：
 * {@code loom.secret-key}（加密主密钥）、{@code loom.data-dir}、{@code loom.git-exe}、
 * {@code loom.model.base-urls}（供应商兜底地址）、数据源与演示账号。
 * 它们要么是密钥，要么是"这台机器装在哪"，都不是业务参数。
 *
 * <h3>种子语义：只补缺，不覆盖</h3>
 * 见 {@link SettingsService#seedMissing()}：库里已经有这一项就一个字节都不动，
 * 管理员改过的值不会在下次重启时被冲回默认值。
 */
public enum AppSetting {

    /** 单次输出上限；{@code models.max_output_tokens} 填了就以模型自己的为准 */
    MODEL_MAX_OUTPUT_TOKENS("model.max-output-tokens", SettingType.INT, "65536",
            "单次输出上限（token），模型自己填了 max_output_tokens 时以模型为准"),

    /** 单次请求超时（秒） */
    MODEL_TIMEOUT_SECONDS("model.timeout-seconds", SettingType.INT, "300",
            "模型请求超时（秒）"),

    /** 建连超时（秒） */
    MODEL_CONNECT_TIMEOUT_SECONDS("model.connect-timeout-seconds", SettingType.INT, "15",
            "模型建连超时（秒）"),

    /**
     * {@code api-direct}（自研 Loop）每次模型调用用的思考强度（DeepSeek 的 {@code reasoning_effort}）。
     *
     * <p>为什么需要它：这个引擎<b>曾经</b>是一次性调用 —— 平台把提示词发给模型，
     * 模型必须一口气把整站代码写回来，没有 tool loop 可以让它"边写边改"。
     * 那时思考在这个形态下没有任何收益，只会吃掉写文件的输出预算：
     * 实测同一个需求、同一个模型（{@code deepseek-flash}），默认强度下 74.5 秒里
     * 65536 的 {@code max_output_tokens} 全花在思考上，正文一个字没剩、站点一个文件都没有。
     *
     * <p><b>现在它有了工具循环</b>（{@code list_files} / {@code read_file} /
     * {@code write_file}），思考的收益变了：想清楚要改哪个文件、改哪一段，
     * 能少走好几轮 —— 但思考仍然要占输出预算，所以默认值维持 {@code low}。
     * {@code minimal} 只在"零文件块重试"时用（见 {@code LlmAgentAdapter}），
     * {@code medium} 及以上留给管理员按需调。
     *
     * <p>另外两个引擎（{@code dsh} / {@code claude-code}）<b>不受这一项影响</b>：
     * 它们自己管自己的思考强度。
     */
    MODEL_REASONING_EFFORT("model.reasoning-effort", SettingType.STRING, "low",
            "自研 Loop（api-direct）每次模型调用用的思考强度（minimal/low/medium/high/max）；"
                    + "它有工具循环，想清楚再动手能少走几轮，但调得太高会明显变慢",
            List.of("minimal", "low", "medium", "high", "max")),

    /** 平台免费 token 额度：每个用户 × 每个平台模型 */
    FREE_TOKEN_QUOTA("free-token-quota", SettingType.LONG, "500000",
            "平台给每个用户在每个平台模型上的免费 token 额度；负数 = 不限"),

    /** Agent 单次运行超时（秒） */
    RUN_TIMEOUT_SECONDS("run-timeout-seconds", SettingType.INT, "900",
            "Agent 单次运行超时（秒）"),

    /**
     * 外部 harness（{@code kind=cli}）跑完之后，要不要核查"站点目录之外有没有被改动"。
     *
     * <p>默认开。关掉之后 {@code OutsideChangeGuard} 完全不做工：开发时同时在改站点和后端源码，
     * 不关就会被自己绊到；生产环境没有理由关它。
     */
    HARNESS_OUTSIDE_CHECK("harness.outside-check", SettingType.BOOLEAN, "true",
            "外部 harness 运行前后核查站点目录之外是否被改动（改动即报错并让本次运行失败）；开发时可关"),

    /** 单站点文件数上限 */
    MAX_SITE_FILES("max-site-files", SettingType.INT, "1000",
            "单站点产物的文件数上限"),

    /** 单站点体积上限（MB） */
    MAX_SITE_SIZE_MB("max-site-size-mb", SettingType.INT, "50",
            "单站点产物的体积上限（MB）"),

    /** 新用户默认站点数上限 */
    DEFAULT_SITE_LIMIT("default-site-limit", SettingType.INT, "2",
            "新用户的默认站点数上限；已存在的用户以 users.site_limit 为准"),

    /**
     * 自助注册开关。<b>默认关闭</b>：账号由管理员在后台创建。
     *
     * <p>为什么默认关而不是默认开：这个平台会给登录用户起 Agent 进程 ——
     * 带 Bash 的 harness（{@code dsh}）<b>能在服务器上执行命令</b>，平台能保证的只是
     * "写不出站点目录"；管理员自己加的、平台认不出来的 {@code cli} 引擎更是连这层都没有
     * （见 {@code agents.command} 与 {@code AgentDtos.AgentView#sandboxed} /
     * {@code AgentView#sandboxNote}）。"谁都能自己注册"等于"谁都能拿到
     * 一个能在服务器上跑东西的账号"，所以默认不开放、需要时由管理员显式打开。
     *
     * <p>关掉后 {@code POST /api/auth/register} 直接拒绝（{@code ErrorCode.REGISTRATION_CLOSED}），
     * 管理员仍可用 {@code POST /api/admin/users} 建账号 —— 接口<b>不删</b>，
     * 打开这一项就能立刻恢复自助注册，不需要重启、也不需要改代码。
     */
    REGISTRATION_ENABLED("registration.enabled", SettingType.BOOLEAN, "false",
            "是否开放自助注册；关闭后不能自助注册，账号由管理员创建（管理员在后台新建用户）");

    private final String key;
    private final SettingType type;
    private final String defaultValue;
    private final String description;
    /** 词表型设置项的合法取值（按"从低到高"的顺序）；空表示不限制取值 */
    private final List<String> choices;

    AppSetting(String key, SettingType type, String defaultValue, String description) {
        this(key, type, defaultValue, description, List.of());
    }

    AppSetting(
            String key, SettingType type, String defaultValue, String description,
            List<String> choices
    ) {
        this.key = key;
        this.type = type;
        this.defaultValue = defaultValue;
        this.description = description;
        this.choices = List.copyOf(choices);
    }

    /** 库里 {@code app_settings.setting_key} 的取值 */
    public String key() {
        return key;
    }

    public SettingType type() {
        return type;
    }

    /** 种子默认值（字符串形态，与库里存的一致） */
    public String defaultValue() {
        return defaultValue;
    }

    /** 后台列表里给管理员看的说明 */
    public String description() {
        return description;
    }

    /** 词表型设置项的合法取值（有序）；空列表表示这一项不限制取值 */
    public List<String> choices() {
        return choices;
    }

    /** 这个值是不是本项的合法取值（大小写不敏感；不限制取值的项恒为 true） */
    public boolean accepts(String value) {
        if (choices.isEmpty()) {
            return value != null && !value.isBlank();
        }
        return value != null && choices.contains(value.trim().toLowerCase(Locale.ROOT));
    }

    /**
     * 校验并归一化一个<b>外部输入</b>，返回要落库的字符串。
     *
     * <p>先按 {@link SettingType} 校验（空值 / 超长 / 数字格式），再对词表型设置项做词表校验，
     * 并<b>统一存小写</b>：{@code "LOW"}、{@code " Low "} 在库里都是 {@code "low"}，
     * 否则下游要拿它去和上游参数比对时又得自己 trim + toLowerCase。
     *
     * @throws BizException {@link ErrorCode#PARAM_INVALID} 值不合法
     */
    public String normalize(String rawValue) {
        String text = type.normalize(key, rawValue);
        if (choices.isEmpty()) {
            return text;
        }
        String lower = text.toLowerCase(Locale.ROOT);
        if (!choices.contains(lower)) {
            throw new BizException(ErrorCode.PARAM_INVALID,
                    "设置项 " + key + " 只接受 " + String.join(" / ", choices)
                            + "（大小写不敏感），收到「" + text + "」");
        }
        return lower;
    }

    /** 默认值的整数形态（只有 INT/LONG 有意义） */
    public int defaultInt() {
        return Integer.parseInt(defaultValue);
    }

    /** 默认值的长整数形态 */
    public long defaultLong() {
        return Long.parseLong(defaultValue);
    }

    /** 按库里的键名反查；未知键返回空（可能是有人手工往表里加了一项） */
    public static Optional<AppSetting> find(String key) {
        if (key == null || key.isBlank()) {
            return Optional.empty();
        }
        String trimmed = key.trim();
        for (AppSetting def : values()) {
            if (def.key.equals(trimmed)) {
                return Optional.of(def);
            }
        }
        return Optional.empty();
    }

    /** 造一条"种子形态"的实体（值 = 默认值），供 {@link SettingsService} 补缺时写入 */
    Setting newSetting() {
        Setting setting = new Setting();
        setting.setKey(key);
        setting.setValue(defaultValue);
        setting.setValueType(type.name());
        setting.setDescription(description);
        return setting;
    }
}
