package com.loom.agent.client;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * 模型客户端：把"一次对话"抽象成协议无关的调用。
 *
 * <p>平台只支持两种协议 —— <b>OpenAI Chat Completions</b> 与 <b>Anthropic Messages</b>，
 * 所有供应商（DeepSeek / 通义 / OpenAI / Anthropic）都落在这两者之内。
 *
 * <p>实现方必须支持<b>流式回调</b>：{@code listener.text(...)} 每收到一段正文就回调一次，
 * 这样浏览器那边的打字机效果才是真的；{@code listener.thinking(...)} 回调思考内容
 * （Anthropic 的 {@code thinking} 块 / DeepSeek 的 {@code reasoning_content}），
 * 它只用于展示，<b>绝不能当正文</b>写进站点文件。
 *
 * <h3>工具调用（tool calls）</h3>
 * 两个协议都支持"模型要求执行一个工具、拿到结果后再继续"。这里是协议无关的那一层：
 * <ul>
 *   <li>请求侧：{@link ChatRequest#tools()} 声明有哪些工具；</li>
 *   <li>回程侧：{@link ChatReply#toolCalls()} 是模型这一轮要求执行的工具；</li>
 *   <li>回灌侧：把 {@link Message#assistantToolCalls(List)} 和
 *       {@link Message#toolResult(String, String)} 追加进 {@link ChatRequest#messages()}，
 *       下一次调用模型就能看到"我调用了什么、结果是什么"。</li>
 * </ul>
 * 客户端只负责<b>协议编码</b>：把同一个 {@link ToolSpec} 翻译成两种协议的报文形状，
 * 再把两种协议的回包翻译回同一个 {@link ToolCall}。真正的工具实现与循环在适配器里。
 */
public interface ModelClient {

    /** 本客户端支持的协议 */
    Protocol protocol();

    /**
     * 发起一次对话。方法阻塞直到结束。
     *
     * @param request 请求（模型、系统提示词、历史消息、可选的工具定义）
     * @param apiKey  明文 API Key，用完即弃，<b>不得记录到日志</b>
     * @param listener 流式回调：正文走 {@link StreamListener#text}，
     *                 思考内容走 {@link StreamListener#thinking}
     * @return 完整的回复与用量（含这一轮模型要求执行的工具）
     */
    ChatReply chat(ChatRequest request, String apiKey, StreamListener listener);

    /**
     * 流式回调：正文与思考内容分成两路。
     *
     * <p>保留成函数式接口（只有 {@link #text(String)} 是抽象方法）：只关心正文的调用方
     * 可以直接写 {@code listener::add}，思考内容会被默认丢弃。
     * 但只要上游给了思考内容，实现方<b>必须</b>调 {@link #thinking(String)} 把它交出去 ——
     * 是不是展示由上层决定，但绝不能静默丢掉（用户要看，而且"思考把预算吃光"要靠它判断）。
     */
    @FunctionalInterface
    interface StreamListener {

        /** 正文增量 */
        void text(String delta);

        /**
         * 思考增量。默认空实现（只关心正文的调用方不用管）。
         *
         * <p><b>不是正文</b>：不要拼进 {@link ChatReply#content()}，更不要写进站点文件。
         */
        default void thinking(String delta) {
        }
    }

    /** 协议 */
    enum Protocol {
        OPENAI,
        ANTHROPIC;

        public static Protocol parse(String value) {
            if (value == null || value.isBlank()) {
                return OPENAI;
            }
            try {
                return valueOf(value.trim().toUpperCase());
            } catch (IllegalArgumentException e) {
                return OPENAI;
            }
        }
    }

    /**
     * 一个工具定义（协议无关）。
     *
     * <p>两种协议的报文形状不同（OpenAI 是
     * {@code {type:"function", function:{name, description, parameters}}}，
     * Anthropic 是 {@code {name, description, input_schema}}），但语义是同一件事：
     * <b>名字 + 给模型看的说明 + 参数 JSON Schema</b>。翻译交给客户端。
     *
     * @param name        工具名（模型用它来调用）
     * @param description 给模型看的说明（要写"什么时候该用"）
     * @param parameters  参数的 JSON Schema，用 Map 表达（客户端负责序列化）
     */
    record ToolSpec(String name, String description, Map<String, Object> parameters) {

        public ToolSpec {
            if (name == null || name.isBlank()) {
                throw new IllegalArgumentException("工具必须有名字");
            }
            description = description == null ? "" : description;
            parameters = parameters == null ? Map.of("type", "object", "properties", Map.of()) : parameters;
        }
    }

    /**
     * 模型要求执行的一次工具调用。
     *
     * <p>{@code arguments} 是<b>原始 JSON 文本</b>（不是已解析的对象）：
     * 两个协议给的东西形态不同 —— OpenAI 的 {@code function.arguments} 本身就是分片字符串，
     * Anthropic 的 {@code input} 是对象 —— 客户端在拼完/序列化之后统一成字符串，
     * 由调用方去 {@code JSON.parse}。这样上层只需要处理一种形态，
     * 而且"参数不是合法 JSON"这件事也能被上层明确报成一次工具错误。
     *
     * @param id        工具调用 id（回灌时必须原样带回，两个协议各自要的那个字段）
     * @param name      工具名
     * @param arguments 参数 JSON 文本；没有参数时是 {@code "{}"}
     */
    record ToolCall(String id, String name, String arguments) {

        public ToolCall {
            name = name == null ? "" : name.trim();
            arguments = arguments == null || arguments.isBlank() ? "{}" : arguments;
        }
    }

    /**
     * 消息里的一段图片（协议无关）。
     *
     * <p>两个协议的报文形状完全不同，但语义只有两件事：<b>是什么格式</b>、<b>字节是什么</b>。
     * <ul>
     *   <li>OpenAI：{@code {"type":"image_url","image_url":{"url":"data:<mime>;base64,<b64>",
     *       "detail":"..."}}}；</li>
     *   <li>Anthropic：{@code {"type":"image","source":{"type":"base64",
     *       "media_type":"<mime>","data":"<b64>"}}}。</li>
     * </ul>
     * 所以这里只留 {@code mime} + {@code base64}，翻译交给两个客户端各自做。
     *
     * <p><b>不带 {@code data:} 前缀</b>：那个前缀是 OpenAI 的 URI 形态，Anthropic 要的是裸
     * base64。把前缀存在这里，Anthropic 那边就得再剥一次 —— 两边各写一份字符串处理，
     * 迟早有一边漏掉。谁需要前缀谁自己拼（{@code dataUrl()}）。
     *
     * @param mime   {@code image/jpeg} / {@code image/png} / {@code image/gif} / {@code image/webp}
     * @param base64 图片内容的 base64（<b>不含</b> {@code data:...;base64,} 前缀）
     */
    record ImagePart(String mime, String base64) {

        public ImagePart {
            if (mime == null || mime.isBlank()) {
                throw new IllegalArgumentException("图片必须声明 mime");
            }
            if (base64 == null || base64.isBlank()) {
                throw new IllegalArgumentException("图片内容为空");
            }
        }

        /** OpenAI 的 {@code image_url.url} 形态 */
        public String dataUrl() {
            return "data:" + mime + ";base64," + base64;
        }
    }

    /**
     * 一条对话消息。
     *
     * <p>三种形态全部由这一个记录表达（多出两个可选字段），而不是拆成三个类型：
     * 消息列表本来就是一个有序的混合序列，拆类型只会让每个客户端都写一遍 switch。
     * <ul>
     *   <li>普通消息：{@code role} + {@code content}；</li>
     *   <li>带工具调用的 assistant 消息：{@code toolCalls} 非空（{@code content} 可能是空串）；</li>
     *   <li>工具结果：{@code role="tool"} + {@code toolCallId} + {@code content}（结果正文）。</li>
     * </ul>
     *
     * <h3>{@link #images()}：这条消息带图</h3>
     * 只有 {@code user} / {@code system} / {@code tool} 能带。厂商对
     * <b>{@code assistant} 消息里的图片直接回 400</b>（DeepSeek 图像理解文档「使用限制」），
     * 而"assistant 回灌历史"恰恰是我们每轮都在做的事 —— 所以这一条不能只靠调用方自觉：
     * 两个客户端在编码时都会按 {@link #acceptsImages()} 再挡一次，
     * {@code assistant} 上的图片<b>连编码都不会进入</b>。
     *
     * @param role        system / user / assistant / tool
     * @param content     正文；工具结果消息里就是结果文本
     * @param toolCalls   assistant 消息里携带的工具调用；其它消息为空
     * @param toolCallId  工具结果消息对应的调用 id；其它消息为 {@code null}
     * @param images      这条消息附带的图片；空 = 纯文本消息（绝大多数消息都是）
     */
    record Message(
            String role, String content, List<ToolCall> toolCalls, String toolCallId,
            List<ImagePart> images
    ) {

        public Message {
            content = content == null ? "" : content;
            toolCalls = toolCalls == null ? List.of() : List.copyOf(toolCalls);
            images = images == null ? List.of() : List.copyOf(images);
        }

        /** 不带图片的四参形态（工具调用 / 工具结果走这里） */
        public Message(String role, String content, List<ToolCall> toolCalls, String toolCallId) {
            this(role, content, toolCalls, toolCallId, List.of());
        }

        /** 普通消息（旧的三参调用点走这里） */
        public Message(String role, String content) {
            this(role, content, List.of(), null, List.of());
        }

        public static Message system(String content) {
            return new Message("system", content);
        }

        public static Message user(String content) {
            return new Message("user", content);
        }

        /** 带图的用户消息（唯一该被用来发图的入口） */
        public static Message user(String content, List<ImagePart> images) {
            return new Message("user", content, List.of(), null, images);
        }

        public static Message assistant(String content) {
            return new Message("assistant", content);
        }

        /**
         * 携带工具调用的 assistant 消息。
         *
         * <p>回灌时必须<b>原样</b>把模型要的那些调用带回去（id 也要一致）：
         * 两个协议都会拿 id 跟后面的结果配对，改一个字符模型就看到"结果对不上"。
         *
         * @param content   模型这一轮的正文（可能为空）
         * @param toolCalls 这一轮要求执行的工具
         */
        public static Message assistantToolCalls(String content, List<ToolCall> toolCalls) {
            return new Message("assistant", content, toolCalls, null);
        }

        /**
         * 一条工具结果（回灌用）。
         *
         * @param toolCallId 对应 {@link ToolCall#id()}
         * @param content    结果文本（成功是内容，失败是错误说明 —— 两者都要让模型看到）
         */
        public static Message toolResult(String toolCallId, String content) {
            return new Message("tool", content, List.of(), toolCallId);
        }

        /** 这条消息是不是"模型要求执行工具" */
        public boolean hasToolCalls() {
            return !toolCalls.isEmpty();
        }

        /** 是不是工具结果消息 */
        public boolean isToolResult() {
            return "tool".equals(role) && toolCallId != null;
        }

        /** 这条消息带了图（要不要把 {@code content} 写成块数组就取决于它） */
        public boolean hasImages() {
            return !images.isEmpty();
        }

        /**
         * 这条消息的角色<b>允许</b>带图吗。
         *
         * <p>厂商只对 {@code assistant} 硬性拒绝，其余三种（{@code user} / {@code system} /
         * {@code tool}）都收。所以这条判据就是"不是 assistant"。
         * <b>客户端必须按它过滤</b>，不能只依赖调用方没往 assistant 上放图 ——
         * 一次误放就是整个请求 400，而错误信息里不会告诉你"是历史里那条 assistant 带的图"。
         */
        public boolean acceptsImages() {
            return !"assistant".equals(role);
        }

        /** 真正该被编码进请求的图片（assistant 上一律为空） */
        public List<ImagePart> effectiveImages() {
            return acceptsImages() ? images : List.of();
        }
    }

    /**
     * 一次请求。
     *
     * <p>超时也在这里，而不是客户端从配置里读：超时是<b>可调业务参数</b>（存在
     * {@code app_settings} 表里），调用方每次请求前读一次再传进来。
     * 于是客户端只依赖"这一次请求说了什么"，不依赖任何配置文件 —— 测试里造一个
     * {@code ChatRequest} 就够了，不需要伪造一套配置。
     *
     * @param provider              供应商标签（只用于日志，不参与路由）
     * @param modelId               <b>上游模型名</b>（请求体里的 {@code model} 参数），
     *                              来自 {@code ModelDef.effectiveUpstreamModel()}，
     *                              <b>不是</b>站内标识 {@code ModelDef.id}
     * @param protocol              协议
     * @param baseUrl               已经解析好的 API 根地址（模型自带 base_url，或按供应商兜底）
     * @param system                系统提示词
     * @param messages              对话历史（不含 system）
     * @param maxTokens             输出上限
     * @param timeoutSeconds        单次请求超时（秒）；&lt;= 0 时客户端取内置下限
     * @param connectTimeoutSeconds 建连超时（秒）；&lt;= 0 时客户端取内置下限
     * @param reasoningEffort       思考强度（{@code minimal/low/medium/high/max}）。
     *                              <b>可空</b>：{@code null} 表示"不发送这个参数"，
     *                              客户端绝不能给所有请求都塞一个默认值 ——
     *                              这只该由调用方按自己的场景决定
     *                              （没有工具循环的一次性调用，思考没有收益，
     *                              只会吃掉写文件的输出预算）。
     * @param tools                 本次可用的工具；<b>空表示不启用工具调用</b>
     *                              （请求体里就不该出现 {@code tools} 字段 ——
     *                              不认这个字段的老兼容端点会直接 400）
     */
    record ChatRequest(
            String provider,
            String modelId,
            Protocol protocol,
            String baseUrl,
            String system,
            List<Message> messages,
            int maxTokens,
            int timeoutSeconds,
            int connectTimeoutSeconds,
            String reasoningEffort,
            List<ToolSpec> tools
    ) {
        public ChatRequest {
            messages = messages == null ? List.of() : List.copyOf(messages);
            tools = tools == null ? List.of() : List.copyOf(tools);
        }

        /** 不带工具、不带思考强度的请求 */
        public ChatRequest(
                String provider,
                String modelId,
                Protocol protocol,
                String baseUrl,
                String system,
                List<Message> messages,
                int maxTokens,
                int timeoutSeconds,
                int connectTimeoutSeconds
        ) {
            this(provider, modelId, protocol, baseUrl, system, messages,
                    maxTokens, timeoutSeconds, connectTimeoutSeconds, null, List.of());
        }

        /** 带思考强度、不带工具的请求 */
        public ChatRequest(
                String provider,
                String modelId,
                Protocol protocol,
                String baseUrl,
                String system,
                List<Message> messages,
                int maxTokens,
                int timeoutSeconds,
                int connectTimeoutSeconds,
                String reasoningEffort
        ) {
            this(provider, modelId, protocol, baseUrl, system, messages,
                    maxTokens, timeoutSeconds, connectTimeoutSeconds, reasoningEffort, List.of());
        }

        /** 这次请求有没有启用工具调用 */
        public boolean hasTools() {
            return !tools.isEmpty();
        }

        /** 换一组消息（工具循环里回灌结果后重新发一次）；其余参数一字不改 */
        public ChatRequest withMessages(List<Message> next) {
            return new ChatRequest(provider, modelId, protocol, baseUrl, system, next,
                    maxTokens, timeoutSeconds, connectTimeoutSeconds, reasoningEffort, tools);
        }

        /** 换思考强度（零文件块重试时降到 minimal） */
        public ChatRequest withReasoningEffort(String effort) {
            return new ChatRequest(provider, modelId, protocol, baseUrl, system, messages,
                    maxTokens, timeoutSeconds, connectTimeoutSeconds, effort, tools);
        }

        /** 换系统提示词（提示词只在第一次调用时拼，循环里不重拼；测试与重试用得到） */
        public ChatRequest withSystem(String nextSystem) {
            return new ChatRequest(provider, modelId, protocol, baseUrl, nextSystem, messages,
                    maxTokens, timeoutSeconds, connectTimeoutSeconds, reasoningEffort, tools);
        }
    }

    /**
     * 一次回复。
     *
     * @param content       完整文本（<b>不含</b>思考内容）
     * @param inputTokens   输入 token（上游没返回时为估算值）
     * @param outputTokens  输出 token（上游没返回时为估算值）
     * @param finishReason  上游的停止原因（OpenAI 的 {@code finish_reason} /
     *                      Anthropic 的 {@code stop_reason}）；拿不到时为 {@code null}。
     *                      {@code length} / {@code max_tokens} 说明是撞上输出上限停的，
     *                      "思考把预算吃光"就靠它判断；{@code tool_calls} / {@code tool_use}
     *                      说明这一轮是在要工具（正文可能为空）
     * @param thinkingChars 这次收到的思考内容字数（0 = 上游没给思考）。
     *                      思考内容本身不在这里（它只用于展示，绝不当正文）
     * @param toolCalls     这一轮模型要求执行的工具；空表示它自己写完了
     */
    record ChatReply(
            String content, int inputTokens, int outputTokens,
            String finishReason, int thinkingChars, List<ToolCall> toolCalls
    ) {
        public ChatReply {
            content = content == null ? "" : content;
            toolCalls = toolCalls == null ? List.of() : List.copyOf(toolCalls);
        }

        /** 不带工具调用、不带诊断信息的回复 */
        public ChatReply(String content, int inputTokens, int outputTokens) {
            this(content, inputTokens, outputTokens, null, 0, List.of());
        }

        /** 不带工具调用的回复（带诊断信息） */
        public ChatReply(String content, int inputTokens, int outputTokens,
                         String finishReason, int thinkingChars) {
            this(content, inputTokens, outputTokens, finishReason, thinkingChars, List.of());
        }

        public int totalTokens() {
            return inputTokens + outputTokens;
        }

        /** 上游这次发过思考内容（无论有没有写完正文） */
        public boolean hadThinking() {
            return thinkingChars > 0;
        }

        /** 停止原因是不是"撞上输出上限"（两个协议的叫法不同） */
        public boolean stoppedByLength() {
            return "length".equals(finishReason) || "max_tokens".equals(finishReason);
        }

        /** 这一轮模型是在要工具（正文可能为空，不能当成"空回复"） */
        public boolean wantsTools() {
            return !toolCalls.isEmpty();
        }
    }

    /** 可变累积工具调用分片（两个协议的流里都是"按 index 分片到达"） */
    final class ToolCallAccumulator {

        private final List<Builder> slots = new ArrayList<>();

        /** 拿到某个 index 的槽位（不够就补齐，中间没有的槽位留空） */
        public Builder at(int index) {
            while (slots.size() <= index) {
                slots.add(new Builder());
            }
            return slots.get(index);
        }

        /** 收尾：丢掉空槽位（没拿到名字的分片是噪音），按 index 顺序返回 */
        public List<ToolCall> finish() {
            List<ToolCall> calls = new ArrayList<>();
            for (int i = 0; i < slots.size(); i++) {
                Builder slot = slots.get(i);
                if (slot.name == null || slot.name.isBlank()) {
                    continue;
                }
                calls.add(new ToolCall(
                        slot.id == null || slot.id.isBlank()
                                // 上游没给 id（少数兼容端点会漏）：造一个稳定的，回灌时才有的配
                                ? "call_" + i : slot.id,
                        slot.name,
                        slot.arguments.toString()));
            }
            return calls;
        }

        /** 一个工具调用的累积器：id 只在第一片里出现，名字与参数都可能被切开 */
        public static final class Builder {
            private String id;
            private String name;
            private final StringBuilder arguments = new StringBuilder();

            public void id(String value) {
                if (value != null && !value.isBlank() && id == null) {
                    id = value;
                }
            }

            /**
             * 累积工具名。
             *
             * <p>两个协议的正常形态都是<b>一次给全</b>（OpenAI 在第一个分片里带
             * {@code function.name}，Anthropic 的 {@code content_block_start} 直接带
             * {@code name}）。所以这里不做无条件字符串相加 —— 那会把"每片都重发完整名字"
             * 的兼容端点拼成 {@code write_filewrite_file}。规则：
             * 第一次非空即采用；之后只有"更长的、以当前值为前缀"的才算补齐。
             */
            public void name(String value) {
                if (value == null || value.isBlank()) {
                    return;
                }
                if (name == null) {
                    name = value;
                    return;
                }
                if (value.length() > name.length() && value.startsWith(name)) {
                    name = value;
                }
            }

            public void arguments(String value) {
                if (value != null && !value.isEmpty()) {
                    arguments.append(value);
                }
            }
        }
    }
}
