package com.loom.agent.client;

import java.util.List;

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
 */
public interface ModelClient {

    /** 本客户端支持的协议 */
    Protocol protocol();

    /**
     * 发起一次对话。方法阻塞直到结束。
     *
     * @param request 请求（模型、系统提示词、历史消息）
     * @param apiKey  明文 API Key，用完即弃，<b>不得记录到日志</b>
     * @param listener 流式回调：正文走 {@link StreamListener#text}，
     *                 思考内容走 {@link StreamListener#thinking}
     * @return 完整的回复与用量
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

    /** 一条对话消息 */
    record Message(String role, String content) {
        public static Message system(String content) {
            return new Message("system", content);
        }

        public static Message user(String content) {
            return new Message("user", content);
        }

        public static Message assistant(String content) {
            return new Message("assistant", content);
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
     *                              （一次性调用、没有工具循环的场景思考没有收益，
     *                              只会吃掉写文件的输出预算）。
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
            String reasoningEffort
    ) {
        /** 不带思考强度的请求（{@code reasoningEffort = null}，不会往请求体里加这个参数） */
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
                    maxTokens, timeoutSeconds, connectTimeoutSeconds, null);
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
     *                      "思考把预算吃光"就靠它判断
     * @param thinkingChars 这次收到的思考内容字数（0 = 上游没给思考）。
     *                      思考内容本身不在这里（它只用于展示，绝不当正文）
     */
    record ChatReply(
            String content, int inputTokens, int outputTokens,
            String finishReason, int thinkingChars
    ) {
        /** 不带诊断信息的回复（没有思考内容的调用方用这个） */
        public ChatReply(String content, int inputTokens, int outputTokens) {
            this(content, inputTokens, outputTokens, null, 0);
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
    }
}
