package com.loom.common.settings;

import com.loom.common.api.BizException;
import com.loom.common.api.ErrorCode;

/**
 * 设置项的<b>值类型</b>。词表固定为 {@code INT / LONG / BOOLEAN / STRING}，落库用枚举名。
 *
 * <p>库里 {@code setting_value} 一律存字符串（只有一列，不为一堆类型各开一列），
 * 类型只是"这一列该怎么解析"的说明。所以：
 * <ul>
 *   <li><b>写入</b>时严格按类型校验并归一化（{@link #normalize}）—— 管理员填错要立刻被拒绝，
 *       不能等到跑起来才发现 {@code max-site-files="五十"}；</li>
 *   <li><b>读取</b>时宽松（见 {@link SettingsService}）：万一有人手工改库写坏了，
 *       退回该键的默认值并打 WARN，不让一次误改把整个接口打挂。</li>
 * </ul>
 */
public enum SettingType {

    /** 32 位整数 */
    INT,
    /** 64 位整数（例如免费额度，单位 token） */
    LONG,
    /** 布尔，只认 {@code true} / {@code false} */
    BOOLEAN,
    /** 任意短字符串 */
    STRING;

    /** 与 {@code app_settings.setting_value VARCHAR(255)} 对齐 */
    static final int MAX_VALUE_LENGTH = 255;

    /** 空值/超长统一的说法，免得三种类型各写一句措辞 */
    private static final String BLANK = "不能为空";

    /**
     * 校验并归一化一个<b>外部输入</b>，返回要落库的字符串。
     *
     * <p>归一化的含义：数字去掉前导零与 {@code +}、布尔统一成小写。
     * 这样 {@code "007"}、{@code "+7"}、{@code "7"} 在库里是同一个值。
     *
     * @param key 设置项键名，只用于拼错误信息
     * @throws BizException {@link ErrorCode#PARAM_INVALID} 值不合法
     */
    public String normalize(String key, String raw) {
        String text = require(key, raw);
        return switch (this) {
            case INT -> Integer.toString(parseInt(key, text));
            case LONG -> Long.toString(parseLong(key, text));
            case BOOLEAN -> Boolean.toString(parseBoolean(key, text));
            case STRING -> text;
        };
    }

    /** 读路径上的宽松解析：不是合法整数时返回 {@code null}，由调用方退回默认值 */
    Integer tryParseInt(String value) {
        try {
            return Integer.valueOf(value.trim());
        } catch (NumberFormatException | NullPointerException e) {
            return null;
        }
    }

    /** 读路径上的宽松解析：不是合法长整数时返回 {@code null} */
    Long tryParseLong(String value) {
        try {
            return Long.valueOf(value.trim());
        } catch (NumberFormatException | NullPointerException e) {
            return null;
        }
    }

    /** 读路径上的宽松解析：只认 true/false（大小写不敏感），其余返回 {@code null} */
    Boolean tryParseBoolean(String value) {
        if (value == null) {
            return null;
        }
        String text = value.trim();
        if ("true".equalsIgnoreCase(text)) {
            return Boolean.TRUE;
        }
        if ("false".equalsIgnoreCase(text)) {
            return Boolean.FALSE;
        }
        return null;
    }

    private String require(String key, String raw) {
        if (raw == null || raw.trim().isEmpty()) {
            throw invalid(key, BLANK);
        }
        String text = raw.trim();
        if (text.length() > MAX_VALUE_LENGTH) {
            throw invalid(key, "最长 " + MAX_VALUE_LENGTH + " 个字符");
        }
        return text;
    }

    private int parseInt(String key, String text) {
        try {
            return Integer.parseInt(text);
        } catch (NumberFormatException e) {
            throw invalid(key, "需要整数，收到「" + text + "」");
        }
    }

    private long parseLong(String key, String text) {
        try {
            return Long.parseLong(text);
        } catch (NumberFormatException e) {
            throw invalid(key, "需要整数，收到「" + text + "」");
        }
    }

    private boolean parseBoolean(String key, String text) {
        if ("true".equalsIgnoreCase(text)) {
            return true;
        }
        if ("false".equalsIgnoreCase(text)) {
            return false;
        }
        throw invalid(key, "只接受 true / false，收到「" + text + "」");
    }

    private static BizException invalid(String key, String reason) {
        return new BizException(ErrorCode.PARAM_INVALID, "设置项 " + key + " " + reason);
    }
}
