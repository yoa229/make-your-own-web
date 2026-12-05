package com.loom.agent.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

import java.util.List;

/**
 * 「我的模型」的请求载体。
 *
 * <h3>用户模型也是自包含的</h3>
 * 名字 + 协议 + base_url + 上游模型名 + Key + 属性，全部由用户自己填。
 * Key 只进不出：请求里有 {@code apiKey}，响应里只有 {@code hasApiKey}。
 *
 * <h3>upstreamModel 是"发给厂商的模型名"</h3>
 * {@code id} 是<b>站内标识</b>（不填就按 {@code name} 自动生成），
 * {@code upstreamModel} 才是请求体里那个 {@code model} 参数（例如 {@code deepseek-chat}）。
 * 两者混用是线上真实故障：显示名生成的 id 发给上游必然 400。
 * <ul>
 *   <li><b>后端不强制必填</b>：{@code null} / 空串都表示"留空"，真正的取值回落到 {@code id}；</li>
 *   <li><b>前端表单必填</b>，并把 {@code id} 当作默认值预填 —— 免得用户又踩同一个坑；</li>
 *   <li>填了就必须是厂商认得的名字：不能有空格，只允许 {@code [A-Za-z0-9._:/-]}
 *       （有些厂商带斜杠，如 {@code meta-llama/Llama-3-70B}）。</li>
 * </ul>
 *
 * <h3>apiKey 的局部更新语义</h3>
 * {@code PATCH} 里 {@code apiKey} 不传或传空串 = <b>不改</b>；传新值 = 替换。
 * 这样前端可以只提交改动过的字段，而不会因为没带 Key 就把已存的 Key 清掉。
 *
 * <h3>upstreamModel 的局部更新语义</h3>
 * {@code PATCH} 里不传 = <b>不改</b>；传空串 = <b>清空</b>（回到"用 id"）。
 * 它和 {@code note} 一类文本字段同一个语义，与 Key 的"空串=不改"刻意不同。
 */
public final class UserModelDtos {

    private UserModelDtos() {
    }

    /**
     * 新建用户模型。
     *
     * @param id            可选。<b>站内标识</b>，不是发给上游的模型名；不填时按 {@code name}
     *                      生成一个未被占用的标识。填了就必须全局唯一（模型 id 是全表主键）。
     * @param upstreamModel 可选。<b>上游模型名</b> = 请求体里的 {@code model}，例如
     *                      {@code deepseek-chat}；留空则回退到 {@code id}
     * @param provider      可选。供应商标签，只用于展示与 base_url 兜底
     */
    public record CreateModelRequest(
            @Size(max = 64, message = "标识最长 64 字符") String id,
            @NotBlank(message = "名称不能为空")
            @Size(max = 80, message = "名称最长 80 字") String name,
            @Size(max = 120, message = "上游模型名最长 120 字符") String upstreamModel,
            List<String> protocols,
            @NotBlank(message = "Base URL 不能为空")
            @Size(max = 255, message = "Base URL 最长 255 字符") String baseUrl,
            @NotBlank(message = "API Key 不能为空")
            @Size(max = 500, message = "API Key 最长 500 字符") String apiKey,
            String provider,
            Integer contextWindow,
            Integer maxOutputTokens,
            Boolean supportsVision,
            @Size(max = 255, message = "备注最长 255 字") String note
    ) {
    }

    /** 局部更新；字段为 {@code null} 表示本次不改 */
    public record UpdateModelRequest(
            @Size(max = 80, message = "名称最长 80 字") String name,
            @Size(max = 120, message = "上游模型名最长 120 字符") String upstreamModel,
            List<String> protocols,
            @Size(max = 255, message = "Base URL 最长 255 字符") String baseUrl,
            @Size(max = 500, message = "API Key 最长 500 字符") String apiKey,
            String provider,
            Integer contextWindow,
            Integer maxOutputTokens,
            Boolean supportsVision,
            @Size(max = 255, message = "备注最长 255 字") String note,
            Boolean enabled
    ) {
    }
}
