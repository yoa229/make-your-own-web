package com.loom.agent.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

import java.util.List;

/**
 * 「我的模型」的请求载体。
 *
 * <h3>用户模型也是自包含的</h3>
 * 名字 + 协议 + base_url + Key + 属性，全部由用户自己填。
 * Key 只进不出：请求里有 {@code apiKey}，响应里只有 {@code hasApiKey}。
 *
 * <h3>apiKey 的局部更新语义</h3>
 * {@code PATCH} 里 {@code apiKey} 不传或传空串 = <b>不改</b>；传新值 = 替换。
 * 这样前端可以只提交改动过的字段，而不会因为没带 Key 就把已存的 Key 清掉。
 */
public final class UserModelDtos {

    private UserModelDtos() {
    }

    /**
     * 新建用户模型。
     *
     * @param id       可选。模型 id 就是发给上游的 {@code model} 名；不填时按 {@code name}
     *                 生成一个未被占用的标识。填了就必须全局唯一（模型 id 是全表主键）。
     * @param provider 可选。供应商标签，只用于展示与 base_url 兜底
     */
    public record CreateModelRequest(
            @Size(max = 64, message = "标识最长 64 字符") String id,
            @NotBlank(message = "名称不能为空")
            @Size(max = 80, message = "名称最长 80 字") String name,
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
