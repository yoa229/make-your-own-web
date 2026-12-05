package com.loom.admin.dto;

import com.loom.agent.dto.AgentDtos;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

import java.util.List;

/**
 * 引擎 / 模型目录的管理端载体。
 *
 * <p>面向普通用户的目录读写只有"看"（{@link AgentDtos}），这里多出来的是"写"：
 * 创建与局部更新。响应直接复用 {@link AgentDtos.AgentView} / {@link AgentDtos.ModelView}，
 * 管理端与前台看到的是同一份投影，不另造一套。
 *
 * <h3>局部更新语义</h3>
 * 更新请求里字段为 {@code null} 表示<b>本次不改</b>。所以：
 * <ul>
 *   <li>{@code enabled} 用 {@code Boolean} 而不是 {@code boolean}，
 *       否则无法区分"没传"和"传了 false"；</li>
 *   <li>文本字段传空串表示<b>清空</b>（落成 null），不传则保持原值；</li>
 *   <li>{@code contextWindow} / {@code maxOutputTokens} 传 {@code 0} 表示清空成"未填写"；</li>
 *   <li>{@code apiKey} 是<b>只写不读</b>的唯一例外：不传或传空串 = 不改，
 *       传新值 = 替换。响应里只有 {@code hasApiKey}，明文与密文都不出去。</li>
 * </ul>
 */
public final class CatalogAdminDtos {

    private CatalogAdminDtos() {
    }

    // ------------------------------------------------------------ 请求：引擎

    /**
     * 新建引擎。
     *
     * @param id 不传就按 {@code name} 生成小写 slug（冲突自动追加序号）
     */
    public record EngineCreateRequest(
            @Size(max = 64, message = "标识最长 64 字符") String id,
            @NotBlank(message = "名称不能为空")
            @Size(max = 80, message = "名称最长 80 字") String name,
            @Size(max = 80, message = "提供方最长 80 字") String vendor,
            @Size(max = 40, message = "版本最长 40 字") String version,
            @Size(max = 500, message = "描述最长 500 字") String description,
            @Size(max = 32, message = "强调色最长 32 字符") String accent,
            List<String> protocols,
            List<String> capabilities,
            Boolean enabled
    ) {
    }

    /** 局部更新引擎；只改传了的字段 */
    public record EngineUpdateRequest(
            @Size(max = 80, message = "名称最长 80 字") String name,
            @Size(max = 80, message = "提供方最长 80 字") String vendor,
            @Size(max = 40, message = "版本最长 40 字") String version,
            @Size(max = 500, message = "描述最长 500 字") String description,
            @Size(max = 32, message = "强调色最长 32 字符") String accent,
            List<String> protocols,
            List<String> capabilities,
            Boolean enabled
    ) {
    }

    // ------------------------------------------------------------ 请求：模型

    /**
     * 新建模型。
     *
     * <p>模型是<b>自包含的配置单元</b>：协议 + base_url + Key 都写在这条记录里。
     *
     * @param id       必填：模型 id 就是上游 API 认的模型名（写错会被上游 400 拒绝）
     * @param protocols 该模型支持的协议；DeepSeek 可以同时支持 OPENAI 与 ANTHROPIC
     * @param apiKey    只写不读：落库前加密，响应里只有 {@code hasApiKey}
     * @param ownerId   不传 = 建<b>平台模型</b>（{@code category='system'}，owner 记当前管理员 id）；
     *                  传了 = 建该用户的私有模型（{@code category='user'}）
     */
    public record ModelCreateRequest(
            @NotBlank(message = "标识不能为空")
            @Size(max = 64, message = "标识最长 64 字符") String id,
            @NotBlank(message = "名称不能为空")
            @Size(max = 80, message = "名称最长 80 字") String name,
            List<String> protocols,
            @Size(max = 255, message = "Base URL 最长 255 字符") String baseUrl,
            @Size(max = 500, message = "API Key 最长 500 字符") String apiKey,
            String provider,
            String ownerId,
            Integer contextWindow,
            Integer maxOutputTokens,
            Boolean supportsVision,
            @Size(max = 500, message = "备注最长 500 字") String note,
            Boolean enabled
    ) {
    }

    /**
     * 局部更新模型；只改传了的字段。
     *
     * <p>{@code apiKey} 不传或传空串 = <b>不改</b>（避免"没带 Key 的局部更新"把已存的 Key 清掉）。
     * <p><b>{@code category} / {@code ownerId} 不在这里</b>：模型是"平台模型"还是"某个人的模型"
     * 在创建时就定了，改归属会让"谁出钱、谁能看见"变得不可追溯。
     */
    public record ModelUpdateRequest(
            @Size(max = 80, message = "名称最长 80 字") String name,
            List<String> protocols,
            @Size(max = 255, message = "Base URL 最长 255 字符") String baseUrl,
            @Size(max = 500, message = "API Key 最长 500 字符") String apiKey,
            String provider,
            Integer contextWindow,
            Integer maxOutputTokens,
            Boolean supportsVision,
            @Size(max = 500, message = "备注最长 500 字") String note,
            Boolean enabled
    ) {
    }

    // ------------------------------------------------------------ 响应

    /**
     * 整份目录（含停用项）。
     *
     * @param engines   全部引擎；{@code models} 字段是该引擎按协议推导出的兼容模型 id（含停用的模型）
     * @param models    全部模型
     * @param protocols 平台支持的协议清单，供前端做下拉选项
     */
    public record CatalogView(
            List<AgentDtos.AgentView> engines,
            List<AgentDtos.ModelView> models,
            List<String> protocols
    ) {
    }
}
