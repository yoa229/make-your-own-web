package com.loom.agent.service;

import com.loom.common.api.BizException;
import com.loom.common.api.ErrorCode;

import java.util.regex.Pattern;

/**
 * 上游模型名的归一化与校验。
 *
 * <h3>它是什么</h3>
 * 请求体里的 {@code model} 参数 —— 厂商文档上写的那个名字，例如
 * {@code deepseek-chat} / {@code gpt-4o-mini} / {@code meta-llama/Llama-3-70B}。
 * 它<b>不是</b>站内标识 {@code models.id}：用户新建模型时 id 是按显示名自动生成的
 * （「我的 DeepSeek」→ {@code my-deepseek}），把它发给上游必然 400。
 *
 * <h3>为什么要校验</h3>
 * 这是一个会被原样塞进 HTTP 请求体的值，常见错误是整行粘贴带了空格或换行
 * （{@code "deepseek-chat "} / {@code "deepseek chat"}），上游回一个含糊的 400。
 * 在保存时就拦下来，比让用户在"运行失败"里猜要省事得多。
 *
 * <p>规则放在这里而不是各服务里：{@code UserModelService}（我的模型）与
 * {@code AdminCatalogService}（管理端目录）共用同一套，避免两边悄悄分叉 ——
 * 与 {@link Protocols} 的分工一致。
 */
public final class UpstreamModels {

    /** 与库里 {@code models.upstream_model VARCHAR(120)} 对齐 */
    public static final int MAX_LENGTH = 120;

    /**
     * 允许的字符集：字母、数字、{@code . _ : / -}，以字母或数字开头。
     *
     * <ul>
     *   <li>不能有空格 —— 那是"整行粘贴"的典型痕迹，上游不认；</li>
     *   <li>要允许 {@code /}：{@code meta-llama/Llama-3-70B}、{@code openai/gpt-4o}；</li>
     *   <li>要允许 {@code :}：{@code qwen2.5:7b}（本地 Ollama 风格）；</li>
     *   <li>要允许 {@code .} 与 {@code -}：{@code gpt-4o-mini}、{@code glm-4.6}。</li>
     * </ul>
     *
     * <p>不强制小写：有的厂商的模型名是大小写敏感的（{@code Llama-3-70B}），
     * 归一化时只 trim，不动大小写 —— 猜错一个大小写同样会被上游拒绝。
     */
    private static final Pattern PATTERN =
            Pattern.compile("^[A-Za-z0-9][A-Za-z0-9._:/-]{0," + (MAX_LENGTH - 1) + "}$");

    private UpstreamModels() {
    }

    /** 是不是"留空"（null 或纯空白），留空 = 回退到 {@code models.id} */
    public static boolean isBlank(String raw) {
        return raw == null || raw.isBlank();
    }

    /**
     * 归一化：{@code null} / 空白 → {@code null}（表示"留空，回退 id"）；
     * 其余 trim 后校验字符集与长度。
     *
     * @param raw 用户/管理员填的值
     * @param what 错误提示里的主语，例如"模型"
     * @throws BizException {@link ErrorCode#PARAM_INVALID} 当格式不合法
     */
    public static String normalize(String raw, String what) {
        if (isBlank(raw)) {
            return null;
        }
        String value = raw.trim();
        if (!PATTERN.matcher(value).matches()) {
            throw new BizException(ErrorCode.PARAM_INVALID,
                    what + "的上游模型名（发给厂商的 model 参数）只能包含字母、数字和 . _ : / -，"
                            + "不能有空格，以字母或数字开头，最长 " + MAX_LENGTH + " 字符，"
                            + "收到的是「" + value + "」");
        }
        return value;
    }
}
