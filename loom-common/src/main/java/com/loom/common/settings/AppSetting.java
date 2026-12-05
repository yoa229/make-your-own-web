package com.loom.common.settings;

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

    /** 平台免费 token 额度：每个用户 × 每个平台模型 */
    FREE_TOKEN_QUOTA("free-token-quota", SettingType.LONG, "500000",
            "平台给每个用户在每个平台模型上的免费 token 额度；负数 = 不限"),

    /** Agent 单次运行超时（秒） */
    RUN_TIMEOUT_SECONDS("run-timeout-seconds", SettingType.INT, "900",
            "Agent 单次运行超时（秒）"),

    /** 单站点文件数上限 */
    MAX_SITE_FILES("max-site-files", SettingType.INT, "1000",
            "单站点产物的文件数上限"),

    /** 单站点体积上限（MB） */
    MAX_SITE_SIZE_MB("max-site-size-mb", SettingType.INT, "50",
            "单站点产物的体积上限（MB）"),

    /** 新用户默认站点数上限 */
    DEFAULT_SITE_LIMIT("default-site-limit", SettingType.INT, "2",
            "新用户的默认站点数上限；已存在的用户以 users.site_limit 为准");

    private final String key;
    private final SettingType type;
    private final String defaultValue;
    private final String description;

    AppSetting(String key, SettingType type, String defaultValue, String description) {
        this.key = key;
        this.type = type;
        this.defaultValue = defaultValue;
        this.description = description;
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
