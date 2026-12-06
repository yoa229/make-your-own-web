package com.loom.agent.dto;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.loom.agent.adapter.EngineSandbox;
import com.loom.agent.adapter.HarnessCommand;
import com.loom.agent.model.AgentDef;
import com.loom.agent.model.Attachment;
import com.loom.agent.model.ChatMessage;
import com.loom.agent.model.ChatSession;
import com.loom.agent.model.ModelDef;
import com.loom.agent.model.ToolEvent;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

import java.util.List;
import java.util.Map;

/** Agent 模块的请求 / 响应载体。 */
public final class AgentDtos {

    private AgentDtos() {
    }

    // ------------------------------------------------------------ 目录

    /**
     * 引擎的对外投影。
     *
     * @param kind      {@code llm} = 平台直接调模型 API；{@code cli} = 起外部 harness 进程
     * @param available 这台机器上能不能用：{@code kind='cli'} 时表示命令能否解析到
     *                  （界面据此置灰并提示"未安装"）；{@code kind='llm'} 恒为 true
     *                  （"有没有配 Key"是<b>某个用户</b>的事，另由 {@code hasApiKey} 表达）
     * @param sandboxed 平台能不能保证"它写不出站点目录" —— <b>不再是</b>"命令里有没有限制参数"。
     *                  三态见 {@code AgentDtos#sandboxedOf} 与 {@link EngineSandbox}：
     *                  <ul>
     *                    <li>{@code claude-code}：{@code true} —— 工具白名单 + 站外写入直接拒绝；
     *                        <b>连命令都执行不了</b>（最严）；</li>
     *                    <li>{@code dsh}：{@code true} —— 有自己的工作区文件沙箱，
     *                        写站外会拿到 {@code [sandbox: file access denied under workspace-write mode]}，
     *                        但<b>能执行任意命令</b>；</li>
     *                    <li>{@code api-direct}（{@code kind='llm'}，<b>自研工具循环</b>）：{@code true} ——
     *                        平台自己的循环只内置三个文件工具（{@code list_files} /
     *                        {@code read_file} / {@code write_file}），<b>没有命令执行</b>，
     *                        每个路径都要过站点目录校验，所以它比 {@code dsh} 更严格；</li>
     *                    <li>认不出来的 {@code cli}：{@code false} + 未限制的说明文案。</li>
     *                  </ul>
     *                  真正的越界仍由 {@code OutsideChangeGuard} 事后核查（两件事互相独立）。
     * @param sandboxNote 给用户看的一句话（{@code 受限 · …} / {@code 未限制 · …}）；
     *                  {@code null} 表示<b>真正</b>不涉及（只有拿不到引擎定义时才会出现），
     *                  界面整块不显示。
     *                  <b>前端不要自己编这类文案</b>：说错（例如把 {@code dsh} 说成"不受沙箱限制"）
     *                  会把用户吓跑 —— 文案一律由后端下发，前端只负责显示。
     */
    public record AgentView(
            String id, String name, String vendor, String version, String description,
            String accent, List<String> protocols, List<String> models,
            List<String> capabilities, boolean enabled, String kind, boolean available,
            boolean sandboxed, String sandboxNote
    ) {
        /**
         * @param models 该引擎能驱动的模型 id（由协议交集推导，不是配置项）
         */
        public static AgentView of(AgentDef def, List<String> compatibleModels) {
            EngineSandbox.Info sandbox = EngineSandbox.of(def);
            return new AgentView(def.getId(), def.getName(), def.getVendor(), def.getVersion(),
                    def.getDescription(), def.getAccent(),
                    def.getProtocols() == null ? List.of() : def.getProtocols(),
                    compatibleModels == null ? List.of() : compatibleModels,
                    def.getCapabilities() == null ? List.of() : def.getCapabilities(),
                    def.isEnabled(), kindOf(def), availableOf(def),
                    sandbox.sandboxed(), sandbox.note());
        }

        public static AgentView of(AgentDef def) {
            return of(def, List.of());
        }

        /** 库里的 kind 可能为空（老数据 / 单测里手工构造的对象）→ 按"直连模型"处理 */
        static String kindOf(AgentDef def) {
            String kind = def.getKind();
            return kind == null || kind.isBlank() ? AgentDef.KIND_LLM : kind;
        }

        /**
         * {@code cli} 才需要机器上真的有那个命令；{@code llm} 是平台自己的能力，
         * 恒为可用（"没配 Key"是用户级的问题，不该把一个引擎在目录里置灰）。
         */
        static boolean availableOf(AgentDef def) {
            return !AgentDef.KIND_CLI.equals(kindOf(def)) || HarnessCommand.available(def.getCommand());
        }

        /**
         * 平台能不能保证"它写不出站点目录"。
         *
         * <p>判据已从"命令里有没有限制参数"改成 {@link EngineSandbox#of}：
         * {@code dsh} 没有工具白名单，但它自己的文件沙箱边界就是工作目录 ——
         * 以前这里返回 {@code false}，界面就跟着报了"不受沙箱限制"，是误报。
         */
        static boolean sandboxedOf(AgentDef def) {
            return EngineSandbox.of(def).sandboxed();
        }

        /** 沙箱说明文案；{@code null} = 不涉及（界面不显示） */
        static String sandboxNoteOf(AgentDef def) {
            return EngineSandbox.of(def).note();
        }
    }

    /**
     * 引擎的<b>公开</b>投影：给未登录的落地页 / 登录页用（{@code GET /api/public/agents}）。
     *
     * <p><b>为什么不复用 {@link AgentView}</b>：那是登录后的目录契约，带着
     * {@code models}（按协议推导出来的兼容模型 id）与 {@code enabled}。匿名接口上
     * 这两个字段都是负担：
     * <ul>
     *   <li>{@code models} 是"模型清单可能漏给任何人"的口子 —— 只要有人
     *       "顺手"把兼容模型传进去（这正是那个字段存在的意义），公开接口就开始
     *       暴露模型 id，而没有任何测试会拦住他。空数组只能靠注释提醒；</li>
     *   <li>{@code enabled} 恒为 {@code true}（公开接口只列启用的引擎），
     *       留在响应里只会让前端以为存在"公开但停用"的条目。</li>
     * </ul>
     * 更小的类型让"公开接口不该暴露什么"变成<b>编译期的事实</b>，而不是注释里的约定。
     *
     * <p>同样的取舍本仓已经有先例：公开站点用 {@link com.loom.site.dto.SiteDtos} 的
     * {@code PublicSiteView}，而不是裁掉几个字段的 {@code SiteView}。
     */
    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record PublicAgentView(
            String id, String name, String vendor, String version, String description,
            String accent, List<String> protocols, List<String> capabilities, String kind,
            boolean sandboxed, String sandboxNote
    ) {
        public static PublicAgentView of(AgentDef def) {
            EngineSandbox.Info sandbox = EngineSandbox.of(def);
            return new PublicAgentView(def.getId(), def.getName(), def.getVendor(),
                    def.getVersion(), def.getDescription(), def.getAccent(),
                    def.getProtocols() == null ? List.of() : List.copyOf(def.getProtocols()),
                    def.getCapabilities() == null ? List.of() : List.copyOf(def.getCapabilities()),
                    AgentView.kindOf(def), sandbox.sandboxed(), sandbox.note());
        }
    }

    /**
     * 模型的对外投影。
     *
     * <p><b>绝对不能</b>把 {@code api_key_cipher}（或明文）放进这里 ——
     * 对外只有 {@code hasApiKey} 这个布尔值。
     *
     * <p>字段一律序列化（包括 null）：这份投影是前端与文档共同遵守的契约，
     * {@code "note": null} 明确表示"没填"，比"字段消失"更好懂。
     *
     * @param upstreamModel 上游模型名（发给厂商的 {@code model} 参数）。
     *                      <b>非敏感字段，可以回显</b>；{@code null} 表示没填 ——
     *                      真正发请求时会回退到 {@code id}，前端可以按
     *                      {@code upstreamModel ?? id} 显示"实际会用哪一个"
     * @param ownerId   归属人：平台模型是<b>管理员 id</b>，用户模型是该用户 id
     * @param category  {@code system}（平台模型，所有人可见）/ {@code user}（用户自建，只有主人可见）。
     *                  <b>判断"是不是平台模型"看这个字段，不要看 {@code ownerId} 是否为 null</b>
     * @param protocols 该模型支持的协议（可多个），与引擎的 protocols 求交集即兼容
     * @param hasApiKey 是否已配置 Key（只回布尔值）
     */
    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record ModelView(
            String id, String name, String upstreamModel, String ownerId, String category,
            String provider,
            List<String> protocols, String baseUrl, boolean hasApiKey,
            Integer contextWindow, String contextWindowLabel, Integer maxOutputTokens,
            boolean supportsVision, String note, boolean enabled
    ) {
        public static ModelView of(ModelDef def) {
            return new ModelView(def.getId(), def.getName(), def.getUpstreamModel(),
                    def.getOwnerId(),
                    def.isPlatform() ? ModelDef.CATEGORY_SYSTEM : ModelDef.CATEGORY_USER,
                    def.getProvider(),
                    def.getProtocols() == null ? List.of() : List.copyOf(def.getProtocols()),
                    def.getBaseUrl(), def.hasApiKey(),
                    def.getContextWindow(), def.contextWindowLabel(), def.getMaxOutputTokens(),
                    def.isSupportsVision(), def.getNote(), def.isEnabled());
        }
    }

    // ------------------------------------------------------------ 会话

    public record ToolEventView(
            String id, String kind, String title, String detail, String status, int duration
    ) {
        public static ToolEventView of(ToolEvent event) {
            return new ToolEventView(event.id(), event.kind(), event.title(), event.detail(),
                    event.status(), event.duration());
        }
    }

    /**
     * 一条消息身上的一张图片（对外投影）。
     *
     * <p><b>为什么不直接下发 base64</b>：图片最大 8 MB，编成 base64 是 10.7 MB ——
     * 一次会话加载（可能几百条消息）就把整张表的图片全塞进 JSON，浏览器会直接卡死。
     * 所以这里只给<b>一个地址</b>（{@link #url}），由浏览器自己按需去取：
     * {@code <img src="/api/attachments/att_...">}，走浏览器缓存，刷新也还在。
     *
     * @param url 读图地址（{@code /api/attachments/{id}}）；它<b>不是</b>公开链接 ——
     *            那个接口每次都要过会话归属校验，别人的会话一律 404
     */
    public record AttachmentView(String id, String filename, String mime, long bytes, String url) {

        /** 读图接口的路径（唯一的一处拼接，前端不自己拼） */
        public static String urlOf(String id) {
            return "/api/attachments/" + id;
        }

        public static AttachmentView of(Attachment attachment) {
            return new AttachmentView(attachment.getId(), attachment.getFilename(),
                    attachment.getMime(), attachment.getBytes(), urlOf(attachment.getId()));
        }
    }

    public record MessageView(
            String id, int seq, String role, String content, String createdAt,
            List<ToolEventView> events, List<AttachmentView> attachments
    ) {
        public static MessageView of(ChatMessage message) {
            return of(message, List.of());
        }

        public static MessageView of(ChatMessage message, List<Attachment> attachments) {
            return new MessageView(message.getId(), message.getSeq(), message.getRole(),
                    message.getContent(),
                    message.getCreatedAt() == null ? null : message.getCreatedAt().toString(),
                    message.getEvents() == null ? List.of()
                            : message.getEvents().stream().map(ToolEventView::of).toList(),
                    attachments == null ? List.of()
                            : attachments.stream().map(AttachmentView::of).toList());
        }
    }

    public record SessionView(
            String id, String siteId, String title, String agentId, String modelId,
            String systemPrompt, String status, int tokens, int contextUsed,
            String createdAt, String updatedAt, List<MessageView> messages
    ) {
        public static SessionView of(ChatSession session, List<ChatMessage> messages) {
            return of(session, messages, Map.of());
        }

        /**
         * @param attachments 消息 id → 这条消息带的图片；没有的键表示没有图
         */
        public static SessionView of(
                ChatSession session, List<ChatMessage> messages,
                Map<String, List<Attachment>> attachments
        ) {
            Map<String, List<Attachment>> images = attachments == null ? Map.of() : attachments;
            return new SessionView(session.getId(), session.getSiteId(), session.getTitle(),
                    session.getAgentId(), session.getModelId(), session.getSystemPrompt(),
                    session.getStatus().name(), session.getTokens(), session.getContextUsed(),
                    session.getCreatedAt() == null ? null : session.getCreatedAt().toString(),
                    session.getUpdatedAt() == null ? null : session.getUpdatedAt().toString(),
                    messages == null ? List.of()
                            : messages.stream()
                            .map(message -> MessageView.of(message,
                                    images.getOrDefault(message.getId(), List.of())))
                            .toList());
        }

        public static SessionView of(ChatSession session) {
            return of(session, List.of(), Map.of());
        }
    }

    // ------------------------------------------------------------ 用量 / 额度

    /**
     * 一个模型上的 token 用量视图（{@code GET /api/users/me/usage}）。
     *
     * <h3>★ {@code unlimited=true} 不再等于"这是我的模型"</h3>
     * 判断归属只看 {@link #category}：{@code system} = 平台提供，{@code user} = 我自己建的。
     * {@code unlimited} 只回答"要不要显示额度条／拦不拦"，两种情况都会出现：
     * <ul>
     *   <li>{@code category='user'}（自建）→ {@code unlimited=true}，
     *       {@code unlimitedReason=user_model}，{@code quotaTokens}/{@code remainingTokens}
     *       为 {@code null}（平台不出这份钱，没有"额度"可言）；</li>
     *   <li>{@code category='system'} 且 {@code models.owner_id == 调用者}（这把 Key 是他出的）
     *       → {@code unlimited=true}，{@code unlimitedReason=model_owner}，
     *       <b>但额度照常回填</b>（{@code quotaTokens=500000}）—— 界面上要写
     *       「系统模型 · 你是所有者，不限额」，而不是把平台额度藏起来；</li>
     *   <li>{@code category='system'} 且 {@code owner_id} 是别人 → {@code unlimited=false}，
     *       正常显示已用 / 剩余。</li>
     * </ul>
     * 第四种：运维把 {@code free-token-quota} 配成负数（全平台不限），
     * 平台模型上是 {@code unlimited=true} + {@code unlimitedReason=byok}，
     * 额度为 {@code null}（"不限"没有具体数字可显示）。
     *
     * <p>平台模型<b>即使一次都没跑过</b>也会出现在这份列表里（{@code tokensUsed=0}），
     * 否则"系统额度"在界面上永远看不见。
     *
     * @param category         {@code system} / {@code user}；<b>判断"是不是我的模型"只看它</b>
     * @param hasApiKey        这个模型配了 Key 没有（只回布尔值，和 {@link ModelView#hasApiKey()} 同义）。
     *                         {@code false} 表示"选它一定会报 {@code 60001 KEY_NOT_CONFIGURED}"——
     *                         设置页据此显示「未配置 Key」，而不是让用户点了才失败
     * @param tokensUsed       该用户在这个模型上累计用掉的 token（真实 usage 累加）
     * @param quotaTokens      平台免费额度（设置项 {@code free-token-quota}，在 {@code app_settings}
     *                         表里）；自建模型或"额度被关掉"时为 null
     * @param remainingTokens  剩余额度 = max(0, 额度 - 已用)；同上为 null
     * @param unlimited        true = 不受平台额度限制（自建模型 / 自己的平台模型 / 运维关掉了额度）
     * @param unlimitedReason  {@link #REASON_USER_MODEL} / {@link #REASON_MODEL_OWNER} /
     *                         {@link #REASON_BYOK}；{@code unlimited=false} 时为 {@code null}
     * @param quotaSource      这个额度数字<b>从哪来</b>：{@link #QUOTA_SOURCE_USER}
     *                         （该用户的专属额度，管理员给他开过小灶）或
     *                         {@link #QUOTA_SOURCE_GLOBAL}（全平台默认值）。
     *                         没有额度数字可显示时（自建模型 / 运维关掉额度）为 {@code null}。
     *                         前端据此在额度旁标一句「专属额度」，而不是把两者混成同一个数
     */
    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record UsageView(
            String modelId, String modelName, String category, boolean hasApiKey, long tokensUsed,
            Long quotaTokens, Long remainingTokens, boolean unlimited, String unlimitedReason,
            String quotaSource
    ) {
        /** 自建模型（{@code category='user'}）：自己填 base_url + Key，平台不限额 */
        public static final String REASON_USER_MODEL = "user_model";

        /** 平台模型，但 {@code owner_id} 就是调用者本人：这把 Key 是他出的，平台不限额 */
        public static final String REASON_MODEL_OWNER = "model_owner";

        /** 平台把 {@code free-token-quota} 配成负数（运维开关）：全平台不设额度 */
        public static final String REASON_BYOK = "byok";

        /**
         * 额度来自 {@code users.quota_limit}：这是<b>这个用户</b>的专属额度，
         * 管理员在「用户管理 → 用户详情 → 额度」里给他设过。
         */
        public static final String QUOTA_SOURCE_USER = "user";

        /**
         * 额度来自 {@code app_settings.free-token-quota}：全平台默认值（默认 50 万），
         * 这个用户在 {@code users.quota_limit} 上是 {@code NULL}。
         */
        public static final String QUOTA_SOURCE_GLOBAL = "global";
    }

    // ------------------------------------------------------------ 运行快照

    /**
     * 正在跑（或刚跑完）的那一轮的对外快照 —— {@code GET /api/sessions/{id}/run}。
     *
     * <p>它回答的是「我离开这一页之后，Agent 到底干了什么」：已经跑了多久、现在卡在
     * 哪个阶段、已经说出了哪些话、调了哪些工具。没有它，用户切回页面只能看着一个
     * 空对话 + 一句「上一轮还在运行」干等 —— 一次真实运行要 60-120 秒。
     *
     * <p>三种状态由同一份结构表达，前端不需要区分 404 与空状态：
     * <ul>
     *   <li>{@code running=true} —— 还在跑，{@code text} / {@code thinking} / {@code tools}
     *       是<b>到目前为止累积的</b>现场；</li>
     *   <li>{@code running=false} 且 {@code startedAt!=null} —— 刚跑完，其余字段是最终状态
     *       （{@code error} 非空表示这次失败或被取消）；</li>
     *   <li>{@code running=false} 且 {@code startedAt=null} —— 这个会话从没跑过（{@link #idle()}）。</li>
     * </ul>
     *
     * <p>字段一律序列化（含 {@code null}）：这份投影是前端与文档共同遵守的契约，
     * {@code "phase": null} 明确表示"还没有阶段可说"，比字段消失更好懂。
     *
     * @param startedAt      开始时间（ISO-8601）；从没跑过时为 {@code null}
     * @param elapsedSeconds 已经跑了多少秒（结束之后冻结在那个值，前端拿它显示「已 N 秒」）
     * @param contextUsed    最近一次模型调用的 token 数（上下文占用）；{@code 0} = 这一轮还没报过。
     *                       轮询接续那条路靠它把上下文指示刷到实时，不必等会话重载
     * @param phase          当前阶段，来自 {@code sink.status(...)} 的原文
     * @param tools          累积的工具事件；服务端每轮最多保留
     *                       {@code RunRegistry.ActiveRun.MAX_TOOLS} 条（超出丢最早的）
     * @param error          失败 / 被取消的原因；正常结束或还在跑时为 {@code null}
     */
    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record RunStateView(
            boolean running, String startedAt, long elapsedSeconds, int contextUsed, String phase,
            String text, String thinking, List<ToolEventView> tools, String error
    ) {
        /** 这个会话从没跑过（也用于"结束快照已经过期"）：字段全空，{@code running=false} */
        public static RunStateView idle() {
            return new RunStateView(false, null, 0L, 0, null, "", "", List.of(), null);
        }
    }

    /**
     * 停止请求的结果（{@code POST /api/sessions/{id}/run/cancel}）。
     *
     * <p>{@code ok=true} 只表示<b>请求已送出</b>：真正停下来要几秒（看门狗杀整棵进程树），
     * 所以前端要接着轮询 {@code GET .../run} 直到 {@code running=false}。
     */
    public record CancelRunResponse(boolean ok, String message) {
    }

    // ------------------------------------------------------------ 请求

    public record SendMessageRequest(
            @NotBlank(message = "内容不能为空")
            @Size(max = 12000, message = "单条消息最长 12000 字") String content,

            /**
             * 这一轮要带的图片 id（先走 {@code POST /api/sessions/{id}/attachments} 拿到的）。
             *
             * <p><b>可为空</b>：不带它就是一条普通文字消息，行为与加图片之前完全一样。
             * <p>服务端会校验：都属于这个会话、都还没绑到别的消息、最多 4 张，
             * 且当前模型 {@code supports_vision = 1}（否则 40017）。
             */
            @Size(max = 4, message = "一条消息最多带 4 张图片")
            List<String> attachmentIds
    ) {
        public SendMessageRequest {
            attachmentIds = attachmentIds == null ? List.of() : List.copyOf(attachmentIds);
        }
    }

    public record UpdateSessionRequest(
            String agentId,
            String modelId,
            @Size(max = 8000, message = "系统提示词最长 8000 字") String systemPrompt
    ) {
    }

    public record CancelResponse(boolean cancelled) {
    }
}
