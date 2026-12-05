package com.loom.agent.client;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.util.Map;

/**
 * 模型接入配置。
 *
 * <p>Base URL 已经<b>跟着模型走</b>（{@code models.base_url}）；这里的 {@code baseUrls}
 * 只是"模型没填 base_url 时按 provider 兜底"的老配置，保留是为了兼容管理员漏填的情况。
 *
 * <p>协议路径（{@code /chat/completions}、{@code /messages}）由各协议客户端自己负责，
 * 因为那属于协议约定而不是部署配置。
 *
 * <h3>曾经在这里、现在不在的三项</h3>
 * {@code timeout-seconds} / {@code connect-timeout-seconds} / {@code max-output-tokens}
 * 是可调业务参数，已经搬进数据库（{@code app_settings}，见
 * {@code com.loom.common.settings.SettingsService}）。前两项由调用方在每次请求时读出来，
 * 通过 {@code ModelClient.ChatRequest} 传给客户端；第三项由 {@code LlmAgentAdapter} 读。
 * 换句话说：<b>模型客户端不再依赖配置</b>，只依赖"这一次请求说了什么"。
 *
 * @param baseUrls 按供应商兜底的 Base URL；模型自己填了 base_url 时以模型为准
 */
@ConfigurationProperties(prefix = "loom.model")
public record ModelProperties(Map<String, String> baseUrls) {

    /** 内置默认 Base URL（按供应商），只在模型没填 base_url 时兜底 */
    private static final Map<String, String> DEFAULTS = Map.of(
            "OPENAI", "https://api.openai.com/v1",
            "DEEPSEEK", "https://api.deepseek.com",
            "QWEN", "https://dashscope.aliyuncs.com/compatible-mode/v1",
            "ANTHROPIC", "https://api.anthropic.com/v1"
    );

    /**
     * 解析一次调用真正要用的 Base URL：模型自己的优先，没填才按供应商兜底。
     */
    public String resolveBaseUrl(String modelBaseUrl, String provider) {
        if (modelBaseUrl != null && !modelBaseUrl.isBlank()) {
            return stripTrailingSlash(modelBaseUrl.trim());
        }
        return baseUrlFor(provider);
    }

    /** 按供应商取 Base URL（模型没填 base_url 时的兜底） */
    public String baseUrlFor(String provider) {
        if (baseUrls != null && provider != null) {
            String configured = baseUrls.get(provider);
            if (configured != null && !configured.isBlank()) {
                return stripTrailingSlash(configured.trim());
            }
        }
        String fallback = DEFAULTS.getOrDefault(
                provider == null ? "" : provider.toUpperCase(), DEFAULTS.get("OPENAI"));
        return stripTrailingSlash(fallback);
    }

    private static String stripTrailingSlash(String url) {
        return url.endsWith("/") ? url.substring(0, url.length() - 1) : url;
    }
}
