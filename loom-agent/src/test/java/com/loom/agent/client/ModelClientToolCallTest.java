package com.loom.agent.client;

import com.fasterxml.jackson.databind.JsonNode;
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

/**
 * 两个协议的 <b>tool calls</b>：请求怎么带工具、流里怎么攒参数、回灌怎么摆消息。
 *
 * <p>用本地 {@link HttpServer} 冒充上游，完全离线。三件事各自独立地钉住：
 * <ol>
 *   <li><b>发得出去</b>：{@code tools} / {@code tool_choice} 真的进了请求体，
 *       而且"没给工具"时请求体里<b>不该</b>出现这个字段（不认它的兼容端点会 400）；</li>
 *   <li><b>收得回来</b>：OpenAI 的 {@code delta.tool_calls} 与 Anthropic 的
 *       {@code input_json_delta} 都是<b>分片</b>，必须按 index 拼完整再交给上层 ——
 *       中途解析只会得到残缺 JSON；</li>
 *   <li><b>回灌格式对得上</b>：OpenAI 是 {@code assistant.tool_calls} +
 *       {@code role:"tool"}；Anthropic 是 assistant 里的 {@code tool_use} 块 +
 *       <b>user</b> 里的 {@code tool_result} 块（它没有 tool 这个角色）。</li>
 * </ol>
 */
class ModelClientToolCallTest {

    private final ObjectMapper mapper = new ObjectMapper();
    private HttpServer server;
    private final List<String> requestBodies = new ArrayList<>();

    @AfterEach
    void tearDown() {
        if (server != null) {
            server.stop(0);
        }
    }

    /** 假上游：记下请求体，回一段固定的 SSE */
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

    private static final ModelClient.ToolSpec LIST_TOOL = new ModelClient.ToolSpec(
            "list_files", "列出站点文件", Map.of("type", "object", "properties", Map.of()));

    private static final ModelClient.ToolSpec WRITE_TOOL = new ModelClient.ToolSpec(
            "write_file", "写一个文件",
            Map.of("type", "object",
                    "properties", Map.of("path", Map.of("type", "string")),
                    "required", List.of("path")));

    private ModelClient.ChatRequest request(
            ModelClient.Protocol protocol, String baseUrl,
            List<ModelClient.Message> messages, List<ModelClient.ToolSpec> tools
    ) {
        return new ModelClient.ChatRequest("DEEPSEEK", "deepseek-flash", protocol, baseUrl,
                "你是网站设计师", messages, 4096, 30, 5, "low", tools);
    }

    // ------------------------------------------------------------ OpenAI

    @Test
    @DisplayName("★ OpenAI：delta.tool_calls 的 arguments 分片必须拼完再解析（中途是残缺 JSON）")
    void openAiAccumulatesToolCallArgumentsAcrossChunks() throws Exception {
        String sse = """
                data: {"choices":[{"delta":{"tool_calls":[{"index":0,"id":"call_1","function":{"name":"read_file","arguments":""}}]}}]}

                data: {"choices":[{"delta":{"tool_calls":[{"index":0,"function":{"arguments":"{\\"path\\":"}}]}}]}

                data: {"choices":[{"delta":{"tool_calls":[{"index":0,"function":{"arguments":"\\"index.html\\"}"}}]}}]}

                data: {"choices":[{"delta":{},"finish_reason":"tool_calls"}],"usage":{"prompt_tokens":10,"completion_tokens":20}}

                data: [DONE]

                """;
        String baseUrl = recordingServer("/chat/completions", sse);
        OpenAiChatClient client = new OpenAiChatClient(mapper);

        ModelClient.ChatReply reply = client.chat(
                request(ModelClient.Protocol.OPENAI, baseUrl,
                        List.of(ModelClient.Message.user("看看首页")),
                        List.of(LIST_TOOL, WRITE_TOOL)),
                "sk-x", delta -> { });

        assertThat(reply.wantsTools()).isTrue();
        assertThat(reply.toolCalls()).hasSize(1);
        ModelClient.ToolCall call = reply.toolCalls().get(0);
        assertThat(call.id()).isEqualTo("call_1");
        assertThat(call.name()).isEqualTo("read_file");
        assertThat(call.arguments())
                .as("三片参数拼起来才是合法 JSON")
                .isEqualTo("{\"path\":\"index.html\"}");
        assertThat(reply.finishReason()).isEqualTo("tool_calls");
        assertThat(reply.content()).as("要工具的那一轮正文可以是空的，而且不能当失败").isEmpty();
    }

    @Test
    @DisplayName("★ OpenAI：一次要两个工具时按 index 分槽，参数不串线")
    void openAiKeepsParallelToolCallsApart() throws Exception {
        String sse = """
                data: {"choices":[{"delta":{"tool_calls":[{"index":0,"id":"call_a","function":{"name":"list_files","arguments":"{}"}}]}}]}

                data: {"choices":[{"delta":{"tool_calls":[{"index":1,"id":"call_b","function":{"name":"write_file","arguments":"{\\"path\\":"}}]}}]}

                data: {"choices":[{"delta":{"tool_calls":[{"index":1,"function":{"arguments":"\\"a.css\\"}"}}]}}]}

                data: {"choices":[{"delta":{},"finish_reason":"tool_calls"}],"usage":{"prompt_tokens":10,"completion_tokens":20}}

                data: [DONE]

                """;
        String baseUrl = recordingServer("/chat/completions", sse);

        ModelClient.ChatReply reply = new OpenAiChatClient(mapper).chat(
                request(ModelClient.Protocol.OPENAI, baseUrl,
                        List.of(ModelClient.Message.user("x")), List.of(LIST_TOOL, WRITE_TOOL)),
                "sk-x", delta -> { });

        assertThat(reply.toolCalls()).extracting(ModelClient.ToolCall::name)
                .containsExactly("list_files", "write_file");
        assertThat(reply.toolCalls().get(0).arguments()).isEqualTo("{}");
        assertThat(reply.toolCalls().get(1).arguments()).isEqualTo("{\"path\":\"a.css\"}");
    }

    @Test
    @DisplayName("★ OpenAI 请求体：tools + tool_choice=auto；回灌是 assistant.tool_calls + role=tool")
    void openAiSendsToolsAndFeedback() throws Exception {
        String baseUrl = recordingServer("/chat/completions", """
                data: {"choices":[{"delta":{"content":"好"}}]}

                data: [DONE]

                """);
        List<ModelClient.Message> messages = List.of(
                ModelClient.Message.user("看看首页"),
                ModelClient.Message.assistantToolCalls("我先读一下",
                        List.of(new ModelClient.ToolCall("call_1", "read_file",
                                "{\"path\":\"index.html\"}"))),
                ModelClient.Message.toolResult("call_1", "<html>旧</html>"));

        new OpenAiChatClient(mapper).chat(
                request(ModelClient.Protocol.OPENAI, baseUrl, messages,
                        List.of(LIST_TOOL, WRITE_TOOL)),
                "sk-x", delta -> { });

        JsonNode body = mapper.readTree(requestBodies.get(0));
        assertThat(body.path("tool_choice").asText()).isEqualTo("auto");
        JsonNode tools = body.path("tools");
        assertThat(tools).hasSize(2);
        assertThat(tools.get(0).path("type").asText()).isEqualTo("function");
        assertThat(tools.get(0).path("function").path("name").asText()).isEqualTo("list_files");
        assertThat(tools.get(0).path("function").path("parameters").path("type").asText())
                .isEqualTo("object");
        assertThat(tools.get(1).path("function").path("parameters").path("required").get(0).asText())
                .isEqualTo("path");

        JsonNode sent = body.path("messages");
        assertThat(sent).hasSize(4); // system + 3
        JsonNode assistant = sent.get(2);
        assertThat(assistant.path("role").asText()).isEqualTo("assistant");
        assertThat(assistant.path("content").asText()).isEqualTo("我先读一下");
        assertThat(assistant.path("tool_calls").get(0).path("id").asText()).isEqualTo("call_1");
        assertThat(assistant.path("tool_calls").get(0).path("type").asText()).isEqualTo("function");
        assertThat(assistant.path("tool_calls").get(0).path("function").path("name").asText())
                .isEqualTo("read_file");
        JsonNode result = sent.get(3);
        assertThat(result.path("role").asText()).isEqualTo("tool");
        assertThat(result.path("tool_call_id").asText()).isEqualTo("call_1");
        assertThat(result.path("content").asText()).isEqualTo("<html>旧</html>");
    }

    @Test
    @DisplayName("OpenAI：没给工具时请求体里不出现 tools（不认这个字段的端点会 400）")
    void openAiOmitsToolsWhenNone() throws Exception {
        String baseUrl = recordingServer("/chat/completions", """
                data: {"choices":[{"delta":{"content":"好"}}]}

                data: [DONE]

                """);

        new OpenAiChatClient(mapper).chat(
                request(ModelClient.Protocol.OPENAI, baseUrl,
                        List.of(ModelClient.Message.user("x")), List.of()),
                "sk-x", delta -> { });

        assertThat(requestBodies.get(0)).doesNotContain("\"tools\"").doesNotContain("tool_choice");
    }

    // ------------------------------------------------------------ Anthropic

    @Test
    @DisplayName("★ Anthropic：content_block_start 的 tool_use + input_json_delta 分片累积")
    void anthropicAccumulatesToolUseInput() throws Exception {
        String sse = """
                event: message_start
                data: {"type":"message_start","message":{"usage":{"input_tokens":12}}}

                event: content_block_start
                data: {"type":"content_block_start","index":0,"content_block":{"type":"tool_use","id":"toolu_1","name":"write_file","input":{}}}

                event: content_block_delta
                data: {"type":"content_block_delta","index":0,"delta":{"type":"input_json_delta","partial_json":"{\\"path\\":\\"index.html\\","}}

                event: content_block_delta
                data: {"type":"content_block_delta","index":0,"delta":{"type":"input_json_delta","partial_json":"\\"content\\":\\"<html>hi</html>\\"}"}}

                event: message_delta
                data: {"type":"message_delta","delta":{"stop_reason":"tool_use"},"usage":{"output_tokens":30}}

                """;
        String baseUrl = recordingServer("/messages", sse);

        ModelClient.ChatReply reply = new AnthropicMessagesClient(mapper).chat(
                request(ModelClient.Protocol.ANTHROPIC, baseUrl,
                        List.of(ModelClient.Message.user("加个页脚")),
                        List.of(WRITE_TOOL)),
                "sk-ant-x", delta -> { });

        assertThat(reply.wantsTools()).isTrue();
        assertThat(reply.content()).isEmpty();
        assertThat(reply.finishReason()).isEqualTo("tool_use");
        ModelClient.ToolCall call = reply.toolCalls().get(0);
        assertThat(call.id()).isEqualTo("toolu_1");
        assertThat(call.name()).isEqualTo("write_file");
        assertThat(call.arguments())
                .as("两片 partial_json 拼完才是合法 JSON")
                .isEqualTo("{\"path\":\"index.html\",\"content\":\"<html>hi</html>\"}");
        assertThat(reply.outputTokens()).isEqualTo(30);
    }

    @Test
    @DisplayName("★ Anthropic 请求体：tools 用 input_schema；tool_result 必须放进 <b>user</b> 消息")
    void anthropicSendsToolsAndToolResults() throws Exception {
        String baseUrl = recordingServer("/messages", """
                event: content_block_delta
                data: {"type":"content_block_delta","delta":{"text":"好"}}

                event: message_delta
                data: {"type":"message_delta","delta":{"stop_reason":"end_turn"},"usage":{"output_tokens":3}}

                """);
        List<ModelClient.Message> messages = List.of(
                ModelClient.Message.user("看看首页"),
                ModelClient.Message.assistantToolCalls("",
                        List.of(new ModelClient.ToolCall("toolu_1", "read_file",
                                "{\"path\":\"index.html\"}"))),
                ModelClient.Message.toolResult("toolu_1", "<html>旧</html>"),
                ModelClient.Message.toolResult("toolu_2", "第二个结果"));

        new AnthropicMessagesClient(mapper).chat(
                request(ModelClient.Protocol.ANTHROPIC, baseUrl, messages,
                        List.of(WRITE_TOOL)),
                "sk-ant-x", delta -> { });

        JsonNode body = mapper.readTree(requestBodies.get(0));
        JsonNode tools = body.path("tools");
        assertThat(tools).hasSize(1);
        assertThat(tools.get(0).path("name").asText()).isEqualTo("write_file");
        assertThat(tools.get(0).path("description").asText()).isEqualTo("写一个文件");
        assertThat(tools.get(0).path("input_schema").path("type").asText()).isEqualTo("object");
        assertThat(tools.get(0).has("type")).as("Anthropic 没有 type:function 这一层").isFalse();

        JsonNode sent = body.path("messages");
        assertThat(sent).hasSize(3);
        assertThat(sent.get(1).path("role").asText()).isEqualTo("assistant");
        JsonNode use = sent.get(1).path("content").get(0);
        assertThat(use.path("type").asText()).isEqualTo("tool_use");
        assertThat(use.path("id").asText()).isEqualTo("toolu_1");
        assertThat(use.path("name").asText()).isEqualTo("read_file");
        assertThat(use.path("input").path("path").asText()).isEqualTo("index.html");

        // 连续两个工具结果合并进同一条 user 消息（Anthropic 没有 tool 这个角色）
        JsonNode results = sent.get(2);
        assertThat(results.path("role").asText()).isEqualTo("user");
        assertThat(results.path("content")).hasSize(2);
        assertThat(results.path("content").get(0).path("type").asText()).isEqualTo("tool_result");
        assertThat(results.path("content").get(0).path("tool_use_id").asText()).isEqualTo("toolu_1");
        assertThat(results.path("content").get(0).path("content").asText()).isEqualTo("<html>旧</html>");
        assertThat(results.path("content").get(1).path("tool_use_id").asText()).isEqualTo("toolu_2");
    }

    @Test
    @DisplayName("Anthropic：没给工具时请求体里不出现 tools")
    void anthropicOmitsToolsWhenNone() throws Exception {
        String baseUrl = recordingServer("/messages", """
                event: content_block_delta
                data: {"type":"content_block_delta","delta":{"text":"好"}}

                """);

        new AnthropicMessagesClient(mapper).chat(
                request(ModelClient.Protocol.ANTHROPIC, baseUrl,
                        List.of(ModelClient.Message.user("x")), List.of()),
                "sk-ant-x", delta -> { });

        assertThat(requestBodies.get(0)).doesNotContain("\"tools\"");
    }
}
