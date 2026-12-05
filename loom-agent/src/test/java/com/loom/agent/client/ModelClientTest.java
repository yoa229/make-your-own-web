package com.loom.agent.client;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 用本地 HttpServer 冒充上游，验证两种协议的流式解析、用量提取与错误处理。
 * 完全离线，不需要真实 API Key。
 */
class ModelClientTest {

    private HttpServer server;

    /** 假上游收到的请求体（断言"参数发没发出去"） */
    private final List<String> requestBodies = new ArrayList<>();

    @AfterEach
    void tearDown() {
        if (server != null) {
            server.stop(0);
        }
    }

    private String startServer(String path, int status, String body, String contentType) throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext(path, exchange -> {
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", contentType);
            exchange.sendResponseHeaders(status, bytes.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(bytes);
            }
        });
        server.start();
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    /** 超时走请求体（生产是 app_settings 里的 model.timeout-seconds / connect-timeout-seconds） */
    private static final int REQUEST_TIMEOUT_SECONDS = 30;
    private static final int CONNECT_TIMEOUT_SECONDS = 5;

    private ModelClient.ChatRequest request(ModelClient.Protocol protocol, String baseUrl, String model) {
        return request(protocol, baseUrl, model, null);
    }

    /** 带思考强度的请求（{@code reasoningEffort = null} 表示"不发这个参数"） */
    private ModelClient.ChatRequest request(
            ModelClient.Protocol protocol, String baseUrl, String model, String reasoningEffort
    ) {
        return new ModelClient.ChatRequest(
                "DEEPSEEK", model, protocol, baseUrl, "你是网站设计师",
                List.of(ModelClient.Message.user("做一个花房网站")), 1024,
                REQUEST_TIMEOUT_SECONDS, CONNECT_TIMEOUT_SECONDS, reasoningEffort);
    }

    /** 假上游：把收到的请求体原样记下来，用于断言"参数有没有被真的发出去" */
    private String recordingServer(String path, String sse) throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext(path, exchange -> {
            requestBodies.add(new String(
                    exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            byte[] bytes = sse.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, bytes.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(bytes);
            }
        });
        server.start();
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    // ------------------------------------------------------------ OpenAI

    @Test
    @DisplayName("OpenAI 协议：逐块解析 delta，并从 usage 取真实 token")
    void openAiStreaming() throws Exception {
        String sse = """
                data: {"choices":[{"delta":{"content":"你好"}}]}

                data: {"choices":[{"delta":{"content":"，世界"}}]}

                data: {"choices":[],"usage":{"prompt_tokens":11,"completion_tokens":7}}

                data: [DONE]

                """;
        String baseUrl = startServer("/chat/completions", 200, sse, "text/event-stream");

        OpenAiChatClient client = new OpenAiChatClient(new ObjectMapper());

        List<String> deltas = new ArrayList<>();
        ModelClient.ChatReply reply = client.chat(
                request(ModelClient.Protocol.OPENAI, baseUrl, "gpt-5.1"), "sk-test", deltas::add);

        assertThat(reply.content()).isEqualTo("你好，世界");
        assertThat(reply.inputTokens()).isEqualTo(11);
        assertThat(reply.outputTokens()).isEqualTo(7);
        assertThat(reply.totalTokens()).isEqualTo(18);
        assertThat(deltas).containsExactly("你好", "，世界");
    }

    @Test
    @DisplayName("★ OpenAI 协议：reasoning_content 走 thinking 回调，不混进正文")
    void openAiReasoningGoesToThinking() throws Exception {
        String sse = """
                data: {"choices":[{"delta":{"reasoning_content":"先想一下花房"}}]}

                data: {"choices":[{"delta":{"reasoning_content":"再收一收配色"}}]}

                data: {"choices":[{"delta":{"content":"花房"}}]}

                data: {"choices":[],"usage":{"prompt_tokens":11,"completion_tokens":7}}

                data: [DONE]

                """;
        String baseUrl = startServer("/chat/completions", 200, sse, "text/event-stream");

        OpenAiChatClient client = new OpenAiChatClient(new ObjectMapper());

        Recorder recorder = new Recorder();
        ModelClient.ChatReply reply = client.chat(
                request(ModelClient.Protocol.OPENAI, baseUrl, "gpt-5.1"), "sk-test", recorder);

        assertThat(reply.content()).isEqualTo("花房");
        assertThat(recorder.texts).containsExactly("花房");
        assertThat(recorder.thoughts)
                .as("DeepSeek 的推理字段要实时交给上层展示，不能被静默丢掉")
                .containsExactly("先想一下花房", "再收一收配色");
    }

    @Test
    @DisplayName("★ OpenAI 协议：只有 reasoning_content 且 finish_reason=length → 报'预算被思考吃光'")
    void openAiReasoningOnlyIsNotUsedAsContent() throws Exception {
        String sse = """
                data: {"choices":[{"delta":{"reasoning_content":"想了很久还是没想好"}}]}

                data: {"choices":[{"delta":{},"finish_reason":"length"}],"usage":{"prompt_tokens":9,"completion_tokens":16384}}

                data: [DONE]

                """;
        String baseUrl = startServer("/chat/completions", 200, sse, "text/event-stream");

        OpenAiChatClient client = new OpenAiChatClient(new ObjectMapper());

        Recorder recorder = new Recorder();
        assertThatThrownBy(() -> client.chat(
                request(ModelClient.Protocol.OPENAI, baseUrl, "gpt-5.1"), "sk-test", recorder))
                .isInstanceOf(ModelCallException.class)
                .hasMessageContaining("思考把输出预算（1024 tokens）吃光了")
                .hasMessageContaining("output_tokens=16384")
                .hasMessageContaining("本次思考")
                // 可执行建议：先调低设置项，再拆小需求，最后才换引擎
                .hasMessageContaining("model.reasoning-effort")
                .hasMessageContaining("dsh / claude-code");

        assertThat(recorder.texts).as("思考内容绝不能当正文").isEmpty();
        assertThat(recorder.thoughts).containsExactly("想了很久还是没想好");
    }

    @Test
    @DisplayName("OpenAI 协议：上游 4xx 抛出可读错误，不泄漏 key")
    void openAiError() throws Exception {
        String baseUrl = startServer("/chat/completions", 401,
                "{\"error\":{\"message\":\"invalid api key\"}}", "application/json");

        OpenAiChatClient client = new OpenAiChatClient(new ObjectMapper());

        assertThatThrownBy(() -> client.chat(
                request(ModelClient.Protocol.OPENAI, baseUrl, "gpt-5.1"), "sk-secret-value", d -> { }))
                .isInstanceOf(ModelCallException.class)
                .hasMessageContaining("401")
                .hasMessageContaining("invalid api key")
                .hasMessageNotContaining("sk-secret-value");
    }

    // ------------------------------------------------------------ Anthropic

    @Test
    @DisplayName("Anthropic 协议：从 content_block_delta 取文本，从 message_* 取用量")
    void anthropicStreaming() throws Exception {
        String sse = """
                event: message_start
                data: {"type":"message_start","message":{"usage":{"input_tokens":12}}}

                event: content_block_delta
                data: {"type":"content_block_delta","delta":{"text":"花房"}}

                event: content_block_delta
                data: {"type":"content_block_delta","delta":{"text":"已就绪"}}

                event: message_delta
                data: {"type":"message_delta","usage":{"output_tokens":5}}

                event: message_stop
                data: {"type":"message_stop"}

                """;
        String baseUrl = startServer("/messages", 200, sse, "text/event-stream");

        AnthropicMessagesClient client = new AnthropicMessagesClient(new ObjectMapper());

        List<String> deltas = new ArrayList<>();
        // 这里只验证 Anthropic 协议的报文解析，模型名是探针值，不是目录里的条目
        ModelClient.ChatReply reply = client.chat(
                request(ModelClient.Protocol.ANTHROPIC, baseUrl, "anthropic-protocol-probe"),
                "sk-ant-test", deltas::add);

        assertThat(reply.content()).isEqualTo("花房已就绪");
        assertThat(reply.inputTokens()).isEqualTo(12);
        assertThat(reply.outputTokens()).isEqualTo(5);
        assertThat(deltas).containsExactly("花房", "已就绪");
    }

    @Test
    @DisplayName("★ Anthropic 协议：thinking 块的 delta 进 thinking 回调，text 块的进正文")
    void anthropicThinkingGoesToThinking() throws Exception {
        String sse = """
                event: message_start
                data: {"type":"message_start","message":{"usage":{"input_tokens":12}}}

                event: content_block_start
                data: {"type":"content_block_start","index":0,"content_block":{"type":"thinking"}}

                event: content_block_delta
                data: {"type":"content_block_delta","index":0,"delta":{"type":"thinking_delta","thinking":"先想一下"}}

                event: content_block_start
                data: {"type":"content_block_start","index":1,"content_block":{"type":"text","text":""}}

                event: content_block_delta
                data: {"type":"content_block_delta","index":1,"delta":{"type":"text_delta","text":"花房"}}

                event: message_delta
                data: {"type":"message_delta","delta":{"stop_reason":"end_turn"},"usage":{"output_tokens":5}}

                """;
        String baseUrl = startServer("/messages", 200, sse, "text/event-stream");

        AnthropicMessagesClient client = new AnthropicMessagesClient(new ObjectMapper());

        Recorder recorder = new Recorder();
        ModelClient.ChatReply reply = client.chat(
                request(ModelClient.Protocol.ANTHROPIC, baseUrl, "deepseek-flash"),
                "sk-ant-test", recorder);

        assertThat(reply.content()).isEqualTo("花房");
        assertThat(recorder.texts).containsExactly("花房");
        assertThat(recorder.thoughts).containsExactly("先想一下");
    }

    @Test
    @DisplayName("上游返回空内容时明确报错，而不是静默成功")
    void emptyReplyFails() throws Exception {
        String baseUrl = startServer("/chat/completions", 200,
                "data: [DONE]\n\n", "text/event-stream");

        OpenAiChatClient client = new OpenAiChatClient(new ObjectMapper());

        assertThatThrownBy(() -> client.chat(
                request(ModelClient.Protocol.OPENAI, baseUrl, "gpt-5.1"), "sk-x", d -> { }))
                .isInstanceOf(ModelCallException.class)
                .hasMessageContaining("模型返回了空内容");
    }

    // ------------------------------------------------------------ 思考强度（reasoning_effort）

    @Test
    @DisplayName("★ reasoning_effort 只在有值时出现在 OpenAI 请求体里（有值才发，不为所有调用方塞默认值）")
    void openAiSendsReasoningEffortOnlyWhenPresent() throws Exception {
        String sse = """
                data: {"choices":[{"delta":{"content":"好"}}]}

                data: [DONE]

                """;
        String baseUrl = recordingServer("/chat/completions", sse);
        OpenAiChatClient client = new OpenAiChatClient(new ObjectMapper());

        client.chat(request(ModelClient.Protocol.OPENAI, baseUrl, "deepseek-flash", "low"),
                "sk-x", d -> { });
        assertThat(requestBodies).hasSize(1);
        assertThat(requestBodies.get(0)).contains("\"reasoning_effort\":\"low\"");

        client.chat(request(ModelClient.Protocol.OPENAI, baseUrl, "deepseek-flash", null),
                "sk-x", d -> { });
        assertThat(requestBodies.get(1))
                .as("null = 不发送这个参数，别的调用方不该被我们替它做决定")
                .doesNotContain("reasoning_effort");
    }

    @Test
    @DisplayName("★ OpenAI 回复带上 finish_reason 与思考字数（'预算被吃光'要靠它判断）")
    void openAiReplyCarriesDiagnostics() throws Exception {
        String sse = """
                data: {"choices":[{"delta":{"reasoning_content":"先想想配色"}}]}

                data: {"choices":[{"delta":{"content":"好的"}}]}

                data: {"choices":[{"delta":{},"finish_reason":"length"}],"usage":{"prompt_tokens":9,"completion_tokens":65536}}

                data: [DONE]

                """;
        String baseUrl = startServer("/chat/completions", 200, sse, "text/event-stream");
        OpenAiChatClient client = new OpenAiChatClient(new ObjectMapper());

        ModelClient.ChatReply reply = client.chat(
                request(ModelClient.Protocol.OPENAI, baseUrl, "deepseek-flash"), "sk-x", d -> { });

        assertThat(reply.content()).isEqualTo("好的");
        assertThat(reply.finishReason()).isEqualTo("length");
        assertThat(reply.thinkingChars()).isEqualTo("先想想配色".length());
        assertThat(reply.hadThinking()).isTrue();
        assertThat(reply.stoppedByLength()).isTrue();
    }

    @Test
    @DisplayName("★ Anthropic 协议的思考强度走顶层 output_config.effort（有值才发）")
    void anthropicSendsOutputConfigOnlyWhenPresent() throws Exception {
        String sse = """
                data: {"type":"content_block_delta","delta":{"text":"花房"}}

                data: {"type":"message_delta","delta":{"stop_reason":"end_turn"},"usage":{"output_tokens":3}}

                """;
        String baseUrl = recordingServer("/messages", sse);
        AnthropicMessagesClient client = new AnthropicMessagesClient(new ObjectMapper());

        client.chat(request(ModelClient.Protocol.ANTHROPIC, baseUrl, "deepseek-flash", "low"),
                "sk-ant-x", d -> { });
        assertThat(requestBodies).hasSize(1);
        assertThat(requestBodies.get(0)).contains("\"output_config\":{\"effort\":\"low\"}");

        client.chat(request(ModelClient.Protocol.ANTHROPIC, baseUrl, "deepseek-flash", null),
                "sk-ant-x", d -> { });
        assertThat(requestBodies.get(1)).doesNotContain("output_config");
    }

    @Test
    @DisplayName("★ Anthropic 回复带上 stop_reason 与思考字数")
    void anthropicReplyCarriesDiagnostics() throws Exception {
        String sse = """
                data: {"type":"content_block_start","index":0,"content_block":{"type":"thinking"}}

                data: {"type":"content_block_delta","index":0,"delta":{"type":"thinking_delta","thinking":"先想一下"}}

                data: {"type":"content_block_delta","index":1,"delta":{"type":"text_delta","text":"花房"}}

                data: {"type":"message_delta","delta":{"stop_reason":"end_turn"},"usage":{"output_tokens":5}}

                """;
        String baseUrl = startServer("/messages", 200, sse, "text/event-stream");
        AnthropicMessagesClient client = new AnthropicMessagesClient(new ObjectMapper());

        ModelClient.ChatReply reply = client.chat(
                request(ModelClient.Protocol.ANTHROPIC, baseUrl, "deepseek-flash"), "sk-ant-x", d -> { });

        assertThat(reply.content()).isEqualTo("花房");
        assertThat(reply.finishReason()).isEqualTo("end_turn");
        assertThat(reply.thinkingChars()).isEqualTo("先想一下".length());
        assertThat(reply.hadThinking()).isTrue();
        assertThat(reply.stoppedByLength()).isFalse();
    }

    // ------------------------------------------------------------ 路由
    @Test
    @DisplayName("按协议选客户端；未知协议报错")
    void factoryRoutesByProtocol() {
        ObjectMapper mapper = new ObjectMapper();
        ModelClientFactory factory = new ModelClientFactory(List.of(
                new OpenAiChatClient(mapper),
                new AnthropicMessagesClient(mapper)));

        assertThat(factory.forProtocol("OPENAI")).isInstanceOf(OpenAiChatClient.class);
        assertThat(factory.forProtocol("anthropic")).isInstanceOf(AnthropicMessagesClient.class);
        assertThat(factory.forProtocol(null)).isInstanceOf(OpenAiChatClient.class);
    }

    @Test
    @DisplayName("供应商的默认 Base URL 各不相同，且可被配置覆盖")
    void baseUrlPerProvider() {
        ModelProperties defaults = new ModelProperties(Map.of());
        assertThat(defaults.baseUrlFor("DEEPSEEK")).isEqualTo("https://api.deepseek.com");
        assertThat(defaults.baseUrlFor("OPENAI")).isEqualTo("https://api.openai.com/v1");
        assertThat(defaults.baseUrlFor("ANTHROPIC")).isEqualTo("https://api.anthropic.com/v1");
        assertThat(defaults.baseUrlFor("QWEN")).contains("dashscope");

        ModelProperties overridden = new ModelProperties(
                Map.of("DEEPSEEK", "http://localhost:9999/v1/"));
        assertThat(overridden.baseUrlFor("DEEPSEEK")).isEqualTo("http://localhost:9999/v1");
    }

    // ------------------------------------------------------------ Base URL 跟着模型走

    @Test
    @DisplayName("★ 模型自带 base_url 优先，没填才按 provider 兜底")
    void modelBaseUrlWins() {
        ModelProperties defaults = new ModelProperties(Map.of());

        assertThat(defaults.resolveBaseUrl("https://my-gateway.example.com/v1/", "DEEPSEEK"))
                .isEqualTo("https://my-gateway.example.com/v1");
        assertThat(defaults.resolveBaseUrl(null, "DEEPSEEK"))
                .isEqualTo("https://api.deepseek.com");
        assertThat(defaults.resolveBaseUrl("   ", "DEEPSEEK"))
                .isEqualTo("https://api.deepseek.com");
    }

    // ------------------------------------------------------------ Anthropic 挂载点

    @Test
    @DisplayName("★ Anthropic 协议优先打 {base}/messages，404 时改打 {base}/anthropic/messages")
    void anthropicFallsBackToAnthropicMount() throws Exception {
        String sse = """
                data: {"type":"content_block_delta","delta":{"text":"花房"}}

                data: {"type":"message_delta","usage":{"output_tokens":3}}

                """;
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/messages", exchange -> {
            byte[] bytes = "{\"error\":\"not found\"}".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(404, bytes.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(bytes);
            }
        });
        server.createContext("/anthropic/messages", exchange -> {
            byte[] bytes = sse.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, bytes.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(bytes);
            }
        });
        server.start();
        String baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();

        AnthropicMessagesClient client = new AnthropicMessagesClient(new ObjectMapper());

        List<String> deltas = new ArrayList<>();
        ModelClient.ChatReply reply = client.chat(
                request(ModelClient.Protocol.ANTHROPIC, baseUrl, "deepseek-flash"),
                "sk-ant-test", deltas::add);

        assertThat(reply.content()).isEqualTo("花房");
        assertThat(deltas).containsExactly("花房");
    }

    @Test
    @DisplayName("Anthropic 端点候选：默认两个，base_url 已带挂载点时不重复拼")
    void anthropicEndpointCandidates() {
        assertThat(AnthropicMessagesClient.candidates("https://api.deepseek.com"))
                .containsExactly(
                        "https://api.deepseek.com/messages",
                        "https://api.deepseek.com/anthropic/messages");
        assertThat(AnthropicMessagesClient.candidates("https://api.deepseek.com/anthropic"))
                .containsExactly("https://api.deepseek.com/anthropic/messages");
        assertThat(AnthropicMessagesClient.candidates("https://api.anthropic.com/v1"))
                .containsExactly(
                        "https://api.anthropic.com/v1/messages",
                        "https://api.anthropic.com/v1/anthropic/messages");
    }

    @Test
    @DisplayName("OpenAI 端点固定是 {base}/chat/completions")
    void openAiEndpoint() {
        assertThat(OpenAiChatClient.endpoint("https://api.deepseek.com"))
                .isEqualTo("https://api.deepseek.com/chat/completions");
        assertThat(OpenAiChatClient.endpoint("https://api.deepseek.com/"))
                .isEqualTo("https://api.deepseek.com/chat/completions");
        assertThat(OpenAiChatClient.endpoint("https://api.openai.com/v1"))
                .isEqualTo("https://api.openai.com/v1/chat/completions");
    }

    /** 同时收集正文与思考内容的监听器：两条路必须分开，不能混 */
    private static final class Recorder implements ModelClient.StreamListener {

        private final List<String> texts = new ArrayList<>();
        private final List<String> thoughts = new ArrayList<>();

        @Override
        public void text(String delta) {
            texts.add(delta);
        }

        @Override
        public void thinking(String delta) {
            thoughts.add(delta);
        }
    }
}
