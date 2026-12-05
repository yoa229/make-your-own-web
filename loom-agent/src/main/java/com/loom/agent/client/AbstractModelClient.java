package com.loom.agent.client;

import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * 两个协议客户端共用的 HTTP 与 SSE 读取逻辑。
 *
 * <p>超时来自<b>每一次请求</b>（{@link ChatRequest#timeoutSeconds()} /
 * {@link ChatRequest#connectTimeoutSeconds()}），不来自配置：它们是可调业务参数，
 * 存在 {@code app_settings} 表里，调用方每次从 {@code SettingsService} 读出来再传进来。
 */
abstract class AbstractModelClient implements ModelClient {

    /** 建连超时下限（秒）：防止有人把值改成 0 之后每次请求立刻失败 */
    private static final int MIN_CONNECT_SECONDS = 5;

    /** 单次请求超时下限（秒） */
    private static final int MIN_REQUEST_SECONDS = 10;

    protected final ObjectMapper mapper;

    /**
     * 复用的 HttpClient。{@code connectTimeout} 是客户端级别的，不能按请求改，
     * 所以这里按"当前请求要求的建连超时"懒建一次；值没变就一直复用同一个实例
     * （HttpClient 自带连接池，每次新建会丢掉连接复用）。
     */
    private volatile HttpClient http;
    private volatile int httpConnectSeconds = -1;

    AbstractModelClient(ObjectMapper mapper) {
        this.mapper = mapper;
    }

    /** 按建连超时懒建/复用 HttpClient */
    protected HttpClient http(int connectTimeoutSeconds) {
        int seconds = Math.max(MIN_CONNECT_SECONDS, connectTimeoutSeconds);
        HttpClient current = http;
        if (current != null && httpConnectSeconds == seconds) {
            return current;
        }
        synchronized (this) {
            if (http == null || httpConnectSeconds != seconds) {
                http = HttpClient.newBuilder()
                        .connectTimeout(Duration.ofSeconds(seconds))
                        .followRedirects(HttpClient.Redirect.NORMAL)
                        .build();
                httpConnectSeconds = seconds;
            }
            return http;
        }
    }

    protected HttpResponse<InputStream> postJson(
            String url, Map<String, String> headers, Object body, ChatRequest request
    ) throws IOException, InterruptedException {
        HttpRequest.Builder builder = HttpRequest.newBuilder()
                .uri(URI.create(url))
                .timeout(Duration.ofSeconds(Math.max(MIN_REQUEST_SECONDS, request.timeoutSeconds())))
                .header("Content-Type", "application/json")
                .header("Accept", "text/event-stream")
                .POST(HttpRequest.BodyPublishers.ofString(
                        mapper.writeValueAsString(body), StandardCharsets.UTF_8));
        headers.forEach(builder::header);
        return http(request.connectTimeoutSeconds())
                .send(builder.build(), HttpResponse.BodyHandlers.ofInputStream());
    }

    /**
     * 逐行读 SSE，把每个 {@code data:} 的负载回调出去。
     * <p>空行与注释行（{@code :} 开头的心跳）会被忽略。
     */
    protected void readSse(InputStream stream, LineHandler handler) throws IOException {
        try (BufferedReader reader = new BufferedReader(
                new InputStreamReader(stream, StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                if (line.isEmpty() || line.startsWith(":")) {
                    continue;
                }
                if (line.startsWith("data:")) {
                    String payload = line.substring(5).trim();
                    if (!payload.isEmpty() && handler.onData(payload)) {
                        return;
                    }
                }
            }
        }
    }

    /** @return true 表示可以停止读取 */
    @FunctionalInterface
    protected interface LineHandler {
        boolean onData(String payload) throws IOException;
    }

    /** 把上游返回的错误体裁短，避免把整页 HTML 抛给用户 */
    protected String describeFailure(int status, InputStream body) {
        String text;
        try {
            text = new String(body.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            text = "";
        }
        text = text.replaceAll("\\s+", " ").trim();
        if (text.length() > 300) {
            text = text.substring(0, 300) + "…";
        }
        return "模型请求失败（HTTP " + status + "）：" + text;
    }

    /**
     * 上游原始帧样本：留下前几条 {@code data:} 负载，每条截断到 400 字符内。
     *
     * <p>只在"解析不出内容"时用来拼错误信息。不同供应商的兼容层字段名并不完全一致，
     * 光看到"没有返回内容"根本没法判断是网关只发了心跳、还是事件结构与预期不同，
     * 所以把原始帧原样留几帧。<b>最多 3 条</b>：足够看出结构，又不会把错误信息撑爆。
     */
    protected static final class Frames {

        /** 留几帧 */
        private static final int MAX_SAMPLES = 3;
        /** 单帧截到多长 */
        private static final int MAX_CHARS = 400;

        private final List<String> samples = new ArrayList<>();

        void add(String payload) {
            if (samples.size() < MAX_SAMPLES) {
                samples.add(payload.length() > MAX_CHARS
                        ? payload.substring(0, MAX_CHARS) + "…" : payload);
            }
        }

        boolean isEmpty() {
            return samples.isEmpty();
        }

        /** 形如 {@code [{"type":"message_start"}, {"type":"ping"}]}，可直接拼进错误信息 */
        @Override
        public String toString() {
            return samples.toString();
        }
    }

    /**
     * 把端点 URL 收窄成"可以写进错误信息"的样子：只留 {@code scheme://host[:port]/path}。
     *
     * <p>去掉 query 与 userinfo —— 有的网关允许把 key 塞在 {@code ?key=} 或
     * {@code https://key@host/} 里，这些内容绝不能跟着错误信息流到日志和前端。
     */
    protected static String displayUrl(String url) {
        if (url == null || url.isBlank()) {
            return "（未配置）";
        }
        String raw = url.trim();
        try {
            URI uri = URI.create(raw);
            String host = uri.getHost();
            if (host == null || host.isEmpty()) {
                return raw;
            }
            StringBuilder out = new StringBuilder();
            out.append(uri.getScheme() == null ? "https" : uri.getScheme()).append("://").append(host);
            if (uri.getPort() > 0) {
                out.append(':').append(uri.getPort());
            }
            String path = uri.getPath();
            if (path != null && !path.isEmpty()) {
                out.append(path);
            }
            return out.toString();
        } catch (IllegalArgumentException e) {
            // 不是合法 URI：原样返回，至少比"（未配置）"有信息量
            return raw;
        }
    }

    /** 上游没返回 usage 时的粗略估算（只用于额度展示） */
    protected static int estimate(String text) {
        if (text == null || text.isBlank()) {
            return 0;
        }
        return Math.max(1, (int) (text.length() * 0.7));
    }

    /**
     * "思考把输出预算吃光了"的公共说法（两个协议共用，免得用户看到两套措辞）。
     *
     * <p>线上真实形态：模型把 {@code max_tokens} 整个花在思考上，正文一个字没写。
     * 用户已经在前端看到了思考内容，但拿不到站点代码 —— 文案要说清预算是多少、
     * 思考占了多少，以及下一步怎么办。
     *
     * @param maxTokens     这次请求声明的输出上限
     * @param outputTokens  上游报的输出 token（0 = 没报）
     * @param thinkingChars 收到的思考内容字数
     */
    protected static String thinkingBudgetExhausted(
            int maxTokens, int outputTokens, int thinkingChars
    ) {
        StringBuilder out = new StringBuilder("思考把输出预算（").append(maxTokens)
                .append(" tokens）吃光了，没有余量写正文");
        if (outputTokens > 0) {
            out.append("（上游报 output_tokens=").append(outputTokens).append("）");
        }
        out.append("；本次思考 ").append(thinkingChars).append(" 字（已在对话里展示，没有写进站点）");
        return out.toString();
    }

    /**
     * 把异常转成一句人能看懂的话。
     * <p>很多网络异常的 {@code getMessage()} 是 null（例如 ConnectException），
     * 直接拼进错误里会变成"调用模型失败：null"，排查时毫无信息量。
     */
    protected static String describe(Throwable e) {
        if (e == null) {
            return "未知错误";
        }
        String message = e.getMessage();
        if (message != null && !message.isBlank()) {
            return message;
        }
        if (e instanceof java.net.ConnectException) {
            return "无法连接到模型服务（地址不可达或被拒绝）";
        }
        if (e instanceof java.net.http.HttpTimeoutException) {
            return "模型服务响应超时";
        }
        if (e instanceof java.net.UnknownHostException) {
            return "无法解析模型服务域名";
        }
        return e.getClass().getSimpleName();
    }
}
