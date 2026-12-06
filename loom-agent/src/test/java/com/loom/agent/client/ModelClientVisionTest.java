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

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 识图请求的<b>协议形状</b>：两种协议各自把"一张图"翻译成什么报文。
 *
 * <p>为什么必须用真上游报文（本地 HttpServer 冒充）来断言，而不是测一个"构造器"：
 * 图片是通过 {@code content} 从<b>字符串变成块数组</b>来表达的，这个形状是厂商文档的硬要求，
 * 写错了在单测里全都"绿"，到了线上就是一次 400 —— 而那句 400 不会告诉你少的是哪个字段。
 *
 * <p>两种形状（DeepSeek 图像理解文档）：
 * <pre>
 *   OpenAI     {"type":"image_url","image_url":{"url":"data:image/png;base64,…","detail":"auto"}}
 *   Anthropic  {"type":"image","source":{"type":"base64","media_type":"image/png","data":"…"}}
 * </pre>
 * 另外还有一条hard rule：<b>{@code assistant} 消息带图会被直接 400</b>，
 * 所以两个客户端都必须在编码时把 assistant 上的图片丢掉（见各个用例的后半段）。
 */
class ModelClientVisionTest {

    private static final String PNG_BASE64 =
            "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mP8z8AAAwAB/wH+RwAAAABJRU5ErkJggg==";

    private static final int REQUEST_TIMEOUT_SECONDS = 30;
    private static final int CONNECT_TIMEOUT_SECONDS = 5;

    private HttpServer server;
    /** 假上游收到的请求体（断言"图片到底发出去了没有、长什么样"） */
    private final List<String> requestBodies = new ArrayList<>();

    private final ObjectMapper mapper = new ObjectMapper();

    @AfterEach
    void tearDown() {
        if (server != null) {
            server.stop(0);
        }
    }

    // ------------------------------------------------------------ OpenAI

    @Test
    @DisplayName("★ OpenAI：带图的消息 content 是块数组（text + image_url），图在 image_url.url 里")
    void openAiEncodesImageUrlBlocks() throws Exception {
        String baseUrl = recordingServer("/chat/completions", """
                data: {"choices":[{"delta":{"content":"图里是一只橘猫"}}]}

                data: [DONE]

                """);

        new OpenAiChatClient(mapper).chat(
                request(ModelClient.Protocol.OPENAI, baseUrl,
                        ModelClient.Message.user("这张图里有什么？", List.of(image("image/png")))),
                "sk-x", delta -> { });

        assertThat(requestBodies).hasSize(1);
        JsonNode body = mapper.readTree(requestBodies.get(0));
        JsonNode content = body.path("messages").get(0).path("content");

        assertThat(content.isArray())
                .as("带图就必须是块数组，字符串里塞不下图片")
                .isTrue();
        assertThat(content.get(0).path("type").asText()).isEqualTo("text");
        assertThat(content.get(0).path("text").asText()).isEqualTo("这张图里有什么？");

        JsonNode image = content.get(1);
        assertThat(image.path("type").asText()).isEqualTo("image_url");
        assertThat(image.path("image_url").path("url").asText())
                .as("base64 走 data: URL，mime 必须是服务端判定出来的那个")
                .isEqualTo("data:image/png;base64," + PNG_BASE64);
        assertThat(image.path("image_url").path("detail").asText())
                .as("单图用 auto（等价 original，识别效果最好）")
                .isEqualTo("auto");
    }

    @Test
    @DisplayName("★ OpenAI：多图（≥2）自动降成 detail=low 省 token，文字块只出现一次")
    void openAiDropsDetailForMultipleImages() throws Exception {
        String baseUrl = recordingServer("/chat/completions", """
                data: {"choices":[{"delta":{"content":"两张图"}}]}

                data: [DONE]

                """);

        new OpenAiChatClient(mapper).chat(
                request(ModelClient.Protocol.OPENAI, baseUrl,
                        ModelClient.Message.user("按这两张的配色来",
                                List.of(image("image/png"), image("image/jpeg")))),
                "sk-x", delta -> { });

        JsonNode content = mapper.readTree(requestBodies.get(0)).path("messages").get(0).path("content");
        // 1 个 text 块 + 2 个 image_url 块
        assertThat(content).hasSize(3);
        assertThat(content.get(1).path("image_url").path("detail").asText()).isEqualTo("low");
        assertThat(content.get(2).path("image_url").path("detail").asText()).isEqualTo("low");
        // 第二个图的 mime 来自判定结果，不是第一个图复制过去的
        assertThat(content.get(2).path("image_url").path("url").asText())
                .startsWith("data:image/jpeg;base64,");
    }

    @Test
    @DisplayName("★ OpenAI：assistant 消息上的图被丢掉（厂商对 assistant 带图直接 400）")
    void openAiNeverSendsImagesOnAssistantMessages() throws Exception {
        String baseUrl = recordingServer("/chat/completions", """
                data: {"choices":[{"delta":{"content":"好"}}]}

                data: [DONE]

                """);

        ModelClient.Message userWithImage =
                ModelClient.Message.user("看看这张图", List.of(image("image/png")));
        // 手工构造一条"带图的 assistant"（回灌历史时最容易被无心造出来那种）
        ModelClient.Message assistantWithImage = new ModelClient.Message(
                "assistant", "我已经看到图了", List.of(), null, List.of(image("image/png")));

        new OpenAiChatClient(mapper).chat(
                request(ModelClient.Protocol.OPENAI, baseUrl,
                        userWithImage, assistantWithImage, ModelClient.Message.user("继续")),
                "sk-x", delta -> { });

        JsonNode messages = mapper.readTree(requestBodies.get(0)).path("messages");
        assertThat(messages.get(0).path("content").isArray()).as("user 带图 → 数组").isTrue();
        assertThat(messages.get(1).path("content").isTextual())
                .as("assistant 的 content 必须还是普通字符串 —— 图片块在编码阶段就被丢了")
                .isTrue();
        assertThat(messages.get(1).path("content").asText()).isEqualTo("我已经看到图了");
        assertThat(imageUrlBlocks(messages))
                .as("整份请求体里只有 user 那一处 image_url 块")
                .isEqualTo(1);
    }

    @Test
    @DisplayName("OpenAI：没有图片的消息仍然是普通字符串 content（既有报文形状一字不改）")
    void openAiKeepsPlainContentWithoutImages() throws Exception {
        String baseUrl = recordingServer("/chat/completions", """
                data: {"choices":[{"delta":{"content":"好"}}]}

                data: [DONE]

                """);

        new OpenAiChatClient(mapper).chat(
                request(ModelClient.Protocol.OPENAI, baseUrl, ModelClient.Message.user("纯文字")),
                "sk-x", delta -> { });

        JsonNode content = mapper.readTree(requestBodies.get(0)).path("messages").get(0).path("content");
        assertThat(content.isTextual()).isTrue();
        assertThat(content.asText()).isEqualTo("纯文字");
    }

    // ------------------------------------------------------------ Anthropic

    @Test
    @DisplayName("★ Anthropic：图是 image 块，source.type=base64 + media_type + data")
    void anthropicEncodesImageSourceBlocks() throws Exception {
        String baseUrl = recordingServer("/messages", """
                data: {"type":"content_block_delta","delta":{"text":"图里是一只橘猫"}}

                data: {"type":"message_delta","delta":{"stop_reason":"end_turn"},"usage":{"output_tokens":3}}

                """);

        new AnthropicMessagesClient(mapper).chat(
                request(ModelClient.Protocol.ANTHROPIC, baseUrl,
                        ModelClient.Message.user("这张图里有什么？", List.of(image("image/png")))),
                "sk-ant-x", delta -> { });

        assertThat(requestBodies).hasSize(1);
        JsonNode content = mapper.readTree(requestBodies.get(0)).path("messages").get(0).path("content");
        assertThat(content.isArray()).isTrue();
        assertThat(content.get(0).path("type").asText()).isEqualTo("text");

        JsonNode image = content.get(1);
        assertThat(image.path("type").asText())
                .as("Anthropic 没有 image_url，图片是独立的 image 块")
                .isEqualTo("image");
        assertThat(image.path("source").path("type").asText()).isEqualTo("base64");
        assertThat(image.path("source").path("media_type").asText()).isEqualTo("image/png");
        // ★ 必须是裸 base64：带 data: 前缀的会被上游拒掉
        assertThat(image.path("source").path("data").asText()).isEqualTo(PNG_BASE64);
    }

    @Test
    @DisplayName("★ Anthropic：assistant 消息上的图同样被丢掉（整份报文只出现一个 image 块）")
    void anthropicNeverSendsImagesOnAssistantMessages() throws Exception {
        String baseUrl = recordingServer("/messages", """
                data: {"type":"content_block_delta","delta":{"text":"好"}}

                data: {"type":"message_delta","delta":{"stop_reason":"end_turn"},"usage":{"output_tokens":3}}

                """);

        ModelClient.Message assistantWithImage = new ModelClient.Message(
                "assistant", "看到了", List.of(), null, List.of(image("image/png")));

        new AnthropicMessagesClient(mapper).chat(
                request(ModelClient.Protocol.ANTHROPIC, baseUrl,
                        ModelClient.Message.user("看看这张图", List.of(image("image/png"))),
                        assistantWithImage,
                        ModelClient.Message.user("继续")),
                "sk-ant-x", delta -> { });

        JsonNode messages = mapper.readTree(requestBodies.get(0)).path("messages");
        assertThat(messages.get(1).path("content").isTextual())
                .as("assistant 的 content 是普通字符串，没有块数组")
                .isTrue();
        long imageBlocks = 0;
        for (JsonNode message : messages) {
            JsonNode content = message.path("content");
            if (!content.isArray()) {
                continue;
            }
            for (JsonNode block : content) {
                if ("image".equals(block.path("type").asText())) {
                    imageBlocks++;
                }
            }
        }
        assertThat(imageBlocks).as("只有 user 那一张图进了请求").isEqualTo(1);
    }

    // ------------------------------------------------------------ 辅助

    private static ModelClient.ImagePart image(String mime) {
        return new ModelClient.ImagePart(mime, PNG_BASE64);
    }

    /** 整份报文里有多少个 {@code {"type":"image_url"}} 块（assistant 上的应当一个都没有） */
    private static int imageUrlBlocks(JsonNode messages) {
        int count = 0;
        for (JsonNode message : messages) {
            JsonNode content = message.path("content");
            if (!content.isArray()) {
                continue;
            }
            for (JsonNode block : content) {
                if ("image_url".equals(block.path("type").asText())) {
                    count++;
                }
            }
        }
        return count;
    }

    private ModelClient.ChatRequest request(
            ModelClient.Protocol protocol, String baseUrl, ModelClient.Message... messages
    ) {
        // system 留空：这样 messages[0] 就是被测的那条消息，下标不会因为多一条 system 而错位
        return new ModelClient.ChatRequest(
                "DEEPSEEK", "deepseek-flash", protocol, baseUrl, null,
                List.of(messages), 1024,
                REQUEST_TIMEOUT_SECONDS, CONNECT_TIMEOUT_SECONDS);
    }

    /** 假上游：记下请求体，回一段最小可用的 SSE */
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
}
