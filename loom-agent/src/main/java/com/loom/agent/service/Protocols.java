package com.loom.agent.service;

import com.loom.common.api.BizException;
import com.loom.common.api.ErrorCode;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 协议清单。id 与展示名都放在这里，前端不再自己维护映射表。
 *
 * <p>归一化（大写、去重、校验）也在这里，引擎与模型的协议列表共用同一套规则 ——
 * 否则"引擎能填的写法"和"模型能填的写法"会悄悄分叉。
 */
public final class Protocols {

    /** 平台支持的协议 id，顺序即展示顺序 */
    public static final List<String> IDS = List.of("OPENAI", "ANTHROPIC");

    private static final Map<String, String> NAMES = names();

    private Protocols() {
    }

    private static Map<String, String> names() {
        Map<String, String> map = new LinkedHashMap<>();
        map.put("OPENAI", "OpenAI 兼容");
        map.put("ANTHROPIC", "Anthropic Messages");
        return Map.copyOf(map);
    }

    public static String displayName(String id) {
        if (id == null || id.isBlank()) {
            return "";
        }
        String normalized = id.trim().toUpperCase(Locale.ROOT);
        return NAMES.getOrDefault(normalized, normalized);
    }

    /**
     * 归一化单个协议：去空白、转大写，必须在 {@link #IDS} 里。
     *
     * @throws BizException {@link ErrorCode#PARAM_INVALID} 当协议不认识
     */
    public static String normalize(String raw) {
        String protocol = raw == null ? null : raw.trim().toUpperCase(Locale.ROOT);
        if (protocol == null || !IDS.contains(protocol)) {
            throw new BizException(ErrorCode.PARAM_INVALID,
                    "协议只能是 " + String.join(" / ", IDS) + "，收到的是「"
                            + (raw == null ? "" : raw) + "」");
        }
        return protocol;
    }

    /**
     * 归一化协议列表：每个都合法、去重保序、不能为空。
     *
     * @param what 用于错误提示主语，例如"引擎" / "模型"
     * @throws BizException {@link ErrorCode#PARAM_INVALID} 当列表为空或含未知协议
     */
    public static List<String> normalizeAll(List<String> raw, String what) {
        if (raw == null || raw.isEmpty()) {
            throw new BizException(ErrorCode.PARAM_INVALID,
                    what + "至少要支持一个协议，可选 " + String.join(" / ", IDS));
        }
        LinkedHashSet<String> normalized = new LinkedHashSet<>();
        for (String item : raw) {
            normalized.add(normalize(item));
        }
        return List.copyOf(new ArrayList<>(normalized));
    }

    public record ProtocolView(String id, String displayName) {
    }

    public static List<ProtocolView> views() {
        return IDS.stream().map(id -> new ProtocolView(id, displayName(id))).toList();
    }
}
