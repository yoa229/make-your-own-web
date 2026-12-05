package com.loom.admin.dto;

import com.loom.agent.dto.AgentDtos;
import com.loom.agent.model.AgentDef;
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
     * @param id      不传就按 {@code name} 生成小写 slug（冲突自动追加序号）
     * @param kind    {@code llm}（直接调模型 API，默认）/ {@code cli}（启动外部 harness 进程）
     * @param command 仅 {@code kind='cli'}：harness 启动命令，<b>kind=cli 时必填</b>。
     *                它是管理员配置，不是用户输入；{@code {prompt}} 占位符见 {@code HarnessCommand}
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
            Boolean enabled,
            String kind,
            @Size(max = 500, message = "启动命令最长 500 字符") String command
    ) {
    }

    /**
     * 局部更新引擎；只改传了的字段。
     *
     * <p>{@code kind} / {@code command} 不传 = 不改。校验是<b>合并之后</b>做的：
     * 把 kind 从 {@code llm} 改成 {@code cli} 却没给 command，会被拒绝 ——
     * 而不是存成一条"看起来是 harness、跑起来报没装"的记录。
     */
    public record EngineUpdateRequest(
            @Size(max = 80, message = "名称最长 80 字") String name,
            @Size(max = 80, message = "提供方最长 80 字") String vendor,
            @Size(max = 40, message = "版本最长 40 字") String version,
            @Size(max = 500, message = "描述最长 500 字") String description,
            @Size(max = 32, message = "强调色最长 32 字符") String accent,
            List<String> protocols,
            List<String> capabilities,
            Boolean enabled,
            String kind,
            @Size(max = 500, message = "启动命令最长 500 字符") String command
    ) {
    }

    // ------------------------------------------------------------ 请求：模型

    /**
     * 新建模型。
     *
     * <p>模型是<b>自包含的配置单元</b>：协议 + base_url + 上游模型名 + Key 都写在这条记录里。
     *
     * @param id            必填：<b>站内标识</b>（全表主键）。它不再是"发给上游的模型名"
     * @param upstreamModel 可选：<b>上游模型名</b> = 请求体里的 {@code model}，例如
     *                      {@code deepseek-chat}；留空则回退到 {@code id}。
     *                      不能有空格，只允许 {@code [A-Za-z0-9._:/-]}
     * @param protocols     该模型支持的协议；DeepSeek 可以同时支持 OPENAI 与 ANTHROPIC
     * @param apiKey        只写不读：落库前加密，响应里只有 {@code hasApiKey}
     * @param ownerId       不传 = 建<b>平台模型</b>（{@code category='system'}，owner 记当前管理员 id）；
     *                      传了 = 建该用户的私有模型（{@code category='user'}）
     */
    public record ModelCreateRequest(
            @NotBlank(message = "标识不能为空")
            @Size(max = 64, message = "标识最长 64 字符") String id,
            @NotBlank(message = "名称不能为空")
            @Size(max = 80, message = "名称最长 80 字") String name,
            @Size(max = 120, message = "上游模型名最长 120 字符") String upstreamModel,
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
     * <p>{@code upstreamModel} 不传 = 不改；传空串 = <b>清空</b>（回到"用 id"）。
     * <p><b>{@code category} / {@code ownerId} 不在这里</b>：模型是"平台模型"还是"某个人的模型"
     * 在创建时就定了，改归属会让"谁出钱、谁能看见"变得不可追溯。
     */
    public record ModelUpdateRequest(
            @Size(max = 80, message = "名称最长 80 字") String name,
            @Size(max = 120, message = "上游模型名最长 120 字符") String upstreamModel,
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
     * 管理端看到的引擎：在 {@link AgentDtos.AgentView} 之上多一个 {@code command}。
     *
     * <p>为什么单开一个类型而不是给 {@code AgentView} 加字段：{@code GET /api/agents}
     * 是<b>登录用户</b>都能调的，而 {@code command} 里有服务器上的可执行文件名与参数
     * —— 那是"这台机器装了什么"，不属于用户数据。管理端要能看见并改它，
     * 普通目录不该有它。公开接口（{@code /api/public/agents}）更是只有 {@code kind}。
     */
    public record AdminEngineView(
            String id, String name, String vendor, String version, String description,
            String accent, List<String> protocols, List<String> models,
            List<String> capabilities, boolean enabled, String kind, boolean available,
            String command
    ) {
        public static AdminEngineView of(AgentDef def, List<String> compatibleModels) {
            AgentDtos.AgentView shared = AgentDtos.AgentView.of(def, compatibleModels);
            return new AdminEngineView(shared.id(), shared.name(), shared.vendor(),
                    shared.version(), shared.description(), shared.accent(), shared.protocols(),
                    shared.models(), shared.capabilities(), shared.enabled(), shared.kind(),
                    shared.available(), def.getCommand());
        }
    }

    /**
     * 整份目录（含停用项）。
     *
     * @param engines   全部引擎；{@code models} 字段是该引擎按协议推导出的兼容模型 id（含停用的模型）
     * @param models    全部模型
     * @param protocols 平台支持的协议清单，供前端做下拉选项
     */
    public record CatalogView(
            List<AdminEngineView> engines,
            List<AgentDtos.ModelView> models,
            List<String> protocols
    ) {
    }
}
