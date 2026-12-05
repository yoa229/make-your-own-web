package com.loom.agent.client;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Anthropic 协议的"上半场硬化"：挂载点缓存、空流诊断、空流重试。
 *
 * <p>背景是线上那次真实故障：DeepSeek 的 Anthropic 兼容端点回 HTTP 200，
 * 流里却只有心跳、一个文本增量都没有，最终只报了一句"模型没有返回任何内容"，
 * 完全没法判断是网关抽风还是协议不匹配。这里的用例把它拆成可断言的行为。
 *
 * <p>全部用本地 {@link HttpServer} 冒充上游，完全离线。
 */
class AnthropicStreamDiagnosticsTest {

    private HttpServer server;

    /** 假上游一共收到几个请求 */
    private final AtomicInteger requests = new AtomicInteger();
    /** 每个挂载点分别收到几个请求 */
    private final Map<String, AtomicInteger> perPath = new ConcurrentHashMap<>();

    /** 正常的一段流：有文本、有 stop_reason */
    private static final String TEXT_STREAM = """
            event: message_start
            data: {"type":"message_start","message":{"usage":{"input_tokens":12}}}

            event: content_block_delta
            data: {"type":"content_block_delta","delta":{"text":"花房"}}

            event: message_delta
            data: {"type":"message_delta","delta":{"stop_reason":"end_turn"},"usage":{"output_tokens":5}}

            event: message_stop
            data: {"type":"message_stop"}

            """;

    /** 线上那次故障的形态：200、有 message_start 与心跳，就是没有文本 */
    private static final String HEARTBEAT_ONLY_STREAM = """
            event: message_start
            data: {"type":"message_start","message":{"usage":{"input_tokens":142}}}

            event: ping
            data: {"type":"ping"}

            event: ping
            data: {"type":"ping"}

            event: message_stop
            data: {"type":"message_stop"}

            """;

    @BeforeEach
    void resetMountCache() {
        // 挂载点是进程内缓存：不清掉的话，别的用例确认过的地址会被这里直接复用
        AnthropicMessagesClient.forgetMounts();
    }

    @AfterEach
    void tearDown() {
        if (server != null) {
            server.stop(0);
        }
    }

    // ------------------------------------------------------------ 用例

    @Test
    @DisplayName("★ 挂载点只探测一次：第一次 2 个请求（404 + 200），第二次只打确认过的那个")
    void mountPointIsCachedAfterFirstProbe() throws Exception {
        String baseUrl = deepSeekLikeUpstream();

        AnthropicMessagesClient client = client();

        ModelClient.ChatReply first = client.chat(request(baseUrl), "sk-ant-test", delta -> { });
        assertThat(first.content()).isEqualTo("花房");
        assertThat(requests.get())
                .as("首次：先打 {base}/messages 拿 404，再打 {base}/anthropic/messages")
                .isEqualTo(2);
        assertThat(hits("/messages")).isEqualTo(1);
        assertThat(hits("/anthropic/messages")).isEqualTo(1);

        int before = requests.get();
        ModelClient.ChatReply second = client.chat(request(baseUrl), "sk-ant-test", delta -> { });
        assertThat(second.content()).isEqualTo("花房");
        assertThat(requests.get() - before)
                .as("第二次调用不再白打一次 404，只打确认过的端点")
                .isEqualTo(1);
        assertThat(hits("/messages"))
                .as("确认过的挂载点之后不再被探测")
                .isEqualTo(1);
        assertThat(hits("/anthropic/messages")).isEqualTo(2);
    }

    @Test
    @DisplayName("★ 空流错误可诊断：事件统计 + 原始帧样本 + 端点，不只是'没有返回内容'")
    void emptyStreamErrorCarriesDiagnostics() throws Exception {
        String baseUrl = startUpstream((path, hitNo) -> Reply.ok(HEARTBEAT_ONLY_STREAM), "/messages");

        assertThatThrownBy(() -> client().chat(request(baseUrl), "sk-ant-secret-value", delta -> { }))
                .isInstanceOf(ModelCallException.class)
                .hasMessageContaining("SSE 事件统计")
                .hasMessageContaining("message_start×1")
                .hasMessageContaining("ping×2")
                .hasMessageContaining("message_stop×1")
                .hasMessageContaining("上游原始帧样本")
                .hasMessageContaining("{\"type\":\"ping\"}")
                .hasMessageContaining("stop_reason=")
                .hasMessageContaining("/messages")
                .hasMessageNotContaining("sk-ant-secret-value");
    }

    @Test
    @DisplayName("★ 空流重试一次就成功：上游正好收到 2 个请求")
    void emptyStreamIsRetriedOnce() throws Exception {
        // /messages 本身就通，所以这里没有额外的挂载点探测：2 个请求 = 空流 1 次 + 重试 1 次
        String baseUrl = startUpstream(
                (path, hitNo) -> hitNo == 1 ? Reply.ok(HEARTBEAT_ONLY_STREAM) : Reply.ok(TEXT_STREAM),
                "/messages");

        List<String> deltas = new ArrayList<>();
        ModelClient.ChatReply reply = client().chat(request(baseUrl), "sk-ant-test", deltas::add);

        assertThat(reply.content()).isEqualTo("花房");
        assertThat(reply.outputTokens()).isEqualTo(5);
        assertThat(requests.get()).isEqualTo(2);
        assertThat(deltas)
                .as("空流那次没有文本可推，重试成功后才推")
                .containsExactly("花房");
    }

    @Test
    @DisplayName("★ 空流重试不会重新探测挂载点：/messages 全程只被打了 1 次 404")
    void emptyRetryDoesNotReprobeMounts() throws Exception {
        String baseUrl = startUpstream((path, hitNo) -> {
            if ("/messages".equals(path)) {
                return Reply.notFound();
            }
            return hitNo == 1 ? Reply.ok(HEARTBEAT_ONLY_STREAM) : Reply.ok(TEXT_STREAM);
        }, "/messages", "/anthropic/messages");

        ModelClient.ChatReply reply = client().chat(request(baseUrl), "sk-ant-test", delta -> { });

        assertThat(reply.content()).isEqualTo("花房");
        assertThat(hits("/messages"))
                .as("探测只发生在第一次尝试里")
                .isEqualTo(1);
        assertThat(hits("/anthropic/messages"))
                .as("第一次空 + 重试一次")
                .isEqualTo(2);
        assertThat(requests.get())
                .as("1 次探测 + 2 次尝试")
                .isEqualTo(3);
    }

    @Test
    @DisplayName("★ stop_reason=max_tokens 且无文本：错误信息点明是长度上限")
    void maxTokensStopWithoutTextSaysLengthLimit() throws Exception {
        String sse = """
                event: message_start
                data: {"type":"message_start","message":{"usage":{"input_tokens":900}}}

                event: message_delta
                data: {"type":"message_delta","delta":{"stop_reason":"max_tokens"},"usage":{"output_tokens":0}}

                event: message_stop
                data: {"type":"message_stop"}

                """;
        String baseUrl = startUpstream((path, hitNo) -> Reply.ok(sse), "/messages");

        assertThatThrownBy(() -> client().chat(request(baseUrl), "sk-ant-test", delta -> { }))
                .isInstanceOf(ModelCallException.class)
                .hasMessageContaining("长度上限")
                .hasMessageContaining("stop_reason=max_tokens")
                .hasMessageContaining("max_tokens=1024");
    }

    @Test
    @DisplayName("end_turn 却没有文本：与 max_tokens 截断区分开，指向协议差异")
    void endTurnStopWithoutTextIsDistinguished() throws Exception {
        String sse = """
                event: message_start
                data: {"type":"message_start","message":{"usage":{"input_tokens":142}}}

                event: message_delta
                data: {"type":"message_delta","delta":{"stop_reason":"end_turn"},"usage":{"output_tokens":0}}

                """;
        String baseUrl = startUpstream((path, hitNo) -> Reply.ok(sse), "/messages");

        assertThatThrownBy(() -> client().chat(request(baseUrl), "sk-ant-test", delta -> { }))
                .isInstanceOf(ModelCallException.class)
                .hasMessageContaining("stop_reason=end_turn")
                .hasMessageContaining("没有任何文本增量")
                .hasMessageNotContaining("长度上限");
    }

    @Test
    @DisplayName("★ 只来思考内容（线上真实形态）：思考照收照推，但正文为空要报'预算被吃光'")
    void thinkingOnlyStreamExplainsItself() throws Exception {
        // 2026-12-05 13:48 真实验证时抓到的报文：DeepSeek 的 Anthropic 端点改回 thinking 块作答，
        // 一口气 16000+ 个 content_block_delta，但没有一个带 text 字段，正文一个字都拼不出来。
        String sse = """
                event: message_start
                data: {"type":"message_start","message":{"id":"33f101e4","type":"message","role":"assistant","model":"deepseek-flash","content":[],"stop_reason":null,"usage":{"input_tokens":152,"output_tokens":0}}}

                event: content_block_start
                data: {"type":"content_block_start","index":0,"content_block":{"type":"thinking","thinking":"","signature":""}}

                event: ping
                data: {"type":"ping"}

                event: content_block_delta
                data: {"type":"content_block_delta","index":0,"delta":{"type":"thinking_delta","thinking":"花房要暖一点"}}

                event: content_block_delta
                data: {"type":"content_block_delta","index":0,"delta":{"type":"thinking_delta","thinking":"配色再收一收"}}

                event: content_block_stop
                data: {"type":"content_block_stop","index":0}

                event: message_delta
                data: {"type":"message_delta","delta":{"stop_reason":"max_tokens"},"usage":{"output_tokens":16384}}

                event: message_stop
                data: {"type":"message_stop"}

                """;
        String baseUrl = startUpstream((path, hitNo) -> Reply.ok(sse), "/messages");

        List<String> thoughts = new ArrayList<>();
        assertThatThrownBy(() -> client().chat(request(baseUrl), "sk-ant-test",
                new ModelClient.StreamListener() {
                    @Override
                    public void text(String delta) {
                    }

                    @Override
                    public void thinking(String delta) {
                        thoughts.add(delta);
                    }
                }))
                .isInstanceOf(ModelCallException.class)
                // 用户已经看到了思考内容：它被推给前端，但没有当正文
                .hasMessageContaining("思考把输出预算（1024 tokens）吃光了")
                .hasMessageContaining("output_tokens=16384")
                .hasMessageContaining("本次思考")
                // 上一轮做好的诊断一条都不能少
                .hasMessageContaining("SSE 事件统计")
                .hasMessageContaining("content_block_delta×2")
                .hasMessageContaining("内容块类型=thinking×1")
                .hasMessageContaining("stop_reason=max_tokens")
                .hasMessageContaining("上游原始帧样本")
                .hasMessageContaining("/messages");

        assertThat(thoughts)
                .as("思考内容照收照推，绝不吞掉")
                .containsExactly("花房要暖一点", "配色再收一收");
        assertThat(requests.get())
                .as("确定性失败：不重试，只打一次上游")
                .isEqualTo(1);
    }

    @Test
    @DisplayName("★ 思考内容边收边推：第一段思考到达监听器后，上游才继续发后面的帧")
    void thinkingIsStreamedWhileTheStreamIsStillOpen() throws Exception {
        CountDownLatch firstThinking = new CountDownLatch(1);
        AtomicBoolean arrivedWhileOpen = new AtomicBoolean(false);

        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/messages", exchange -> {
            exchange.getResponseHeaders().add("Content-Type", "text/event-stream");
            // 长度 0 = chunked：写一段就能立刻到对端，而不是等整个响应体攒完
            exchange.sendResponseHeaders(200, 0);
            try (OutputStream out = exchange.getResponseBody()) {
                write(out, """
                        event: message_start
                        data: {"type":"message_start","message":{"usage":{"input_tokens":12}}}

                        event: content_block_start
                        data: {"type":"content_block_start","index":0,"content_block":{"type":"thinking"}}

                        event: content_block_delta
                        data: {"type":"content_block_delta","index":0,"delta":{"type":"thinking_delta","thinking":"先想一下"}}

                        """);
                // 客户端必须在流还开着的时候就把这段思考推出去，否则这里会等到超时
                arrivedWhileOpen.set(firstThinking.await(5, TimeUnit.SECONDS));
                write(out, """
                        event: content_block_delta
                        data: {"type":"content_block_delta","index":0,"delta":{"type":"text","text":"花房"}}

                        event: message_delta
                        data: {"type":"message_delta","delta":{"stop_reason":"end_turn"},"usage":{"output_tokens":5}}

                        """);
            } catch (Exception ignored) {
                // 客户端提前断开：这个用例不关心
            }
        });
        server.start();
        String baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();

        List<String> thoughts = new ArrayList<>();
        ModelClient.ChatReply reply = client().chat(request(baseUrl), "sk-ant-test",
                new ModelClient.StreamListener() {
                    @Override
                    public void text(String delta) {
                    }

                    @Override
                    public void thinking(String delta) {
                        thoughts.add(delta);
                        firstThinking.countDown();
                    }
                });

        assertThat(reply.content()).isEqualTo("花房");
        assertThat(thoughts).containsExactly("先想一下");
        assertThat(arrivedWhileOpen)
                .as("思考内容要在流还没结束时推给上层，不能攒到最后一次性发")
                .isTrue();
    }

    // ------------------------------------------------------------ 打桩

    /** 往响应里写一段 SSE 并立刻刷出去（chunked 模式下对端马上收到） */
    private static void write(OutputStream out, String frames) throws IOException {
        out.write(frames.getBytes(StandardCharsets.UTF_8));
        out.flush();
    }

    /** 假上游的一帧回应 */
    private record Reply(int status, String body) {
        static Reply ok(String body) {
            return new Reply(200, body);
        }

        static Reply notFound() {
            return new Reply(404, "{\"error\":\"not found\"}");
        }
    }

    @FunctionalInterface
    private interface Responder {
        /**
         * @param path  请求路径
         * @param hitNo 这个路径第几次被请求（从 1 开始）
         */
        Reply reply(String path, int hitNo);
    }

    /**
     * 起一个假上游。
     *
     * @param responder 按 (路径, 该路径第几次被请求) 决定返回什么
     * @param paths     要注册的挂载点
     * @return base_url（不带挂载点，和模型配置里的 base_url 一样）
     */
    private String startUpstream(Responder responder, String... paths) throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        for (String path : paths) {
            server.createContext(path, exchange -> {
                requests.incrementAndGet();
                int hitNo = perPath.computeIfAbsent(path, key -> new AtomicInteger()).incrementAndGet();
                Reply reply = responder.reply(path, hitNo);
                byte[] bytes = reply.body().getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().add("Content-Type", "text/event-stream");
                exchange.sendResponseHeaders(reply.status(), bytes.length);
                try (OutputStream out = exchange.getResponseBody()) {
                    out.write(bytes);
                }
            });
        }
        server.start();
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    /** DeepSeek 的形状：Anthropic 端点不在 /messages，而在 /anthropic/messages */
    private String deepSeekLikeUpstream() throws IOException {
        return startUpstream((path, hitNo) -> "/messages".equals(path)
                ? Reply.notFound() : Reply.ok(TEXT_STREAM), "/messages", "/anthropic/messages");
    }

    private int hits(String path) {
        AtomicInteger counter = perPath.get(path);
        return counter == null ? 0 : counter.get();
    }

    private static AnthropicMessagesClient client() {
        return new AnthropicMessagesClient(new ObjectMapper());
    }

    /** 就是线上那套组合：claude-code 引擎 + deepseek-flash，走 Anthropic 协议 */
    private static ModelClient.ChatRequest request(String baseUrl) {
        return new ModelClient.ChatRequest(
                "DEEPSEEK", "deepseek-flash", ModelClient.Protocol.ANTHROPIC, baseUrl,
                "你是网站设计师",
                List.of(ModelClient.Message.user("做一个花房网站")), 1024, 30, 5);
    }
}
