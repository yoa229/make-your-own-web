package com.loom.agent.client;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.io.InputStream;
import java.net.http.HttpResponse;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Anthropic Messages 协议。
 *
 * <p>与 OpenAI 的差别：system 是顶层字段而不是 message；鉴权用 {@code x-api-key}；
 * 流式事件的文本在 {@code content_block_delta.delta.text}。
 *
 * <h3>端点挂载点</h3>
 * Anthropic 官方把 Messages 挂在 {@code {base}/messages}（base 一般是
 * {@code https://api.anthropic.com/v1}）；而 DeepSeek 等厂商把 Anthropic 兼容端点
 * 挂在 {@code {base}/anthropic/messages} 下。模型只有一个 {@code base_url} 字段，
 * 所以这里按顺序试两个挂载点：{@code /messages} 优先，上游回 404（= 这个挂载点不存在）
 * 时再试 {@code /anthropic/messages}，并把结果打日志。
 * <p>只有 404 才换挂载点 —— 401 / 400 / 5xx 都说明地址是对的，换地址只会掩盖真正的问题。
 * <p>探测成功一次之后会记住结果（{@link #MOUNT_CACHE}），后续调用直接打确认过的地址：
 * 每次都先白打一个 404 不但多一个往返，还会让"到底是超时还是地址错"更难判断。
 *
 * <h3>空流</h3>
 * 兼容端点偶尔会返回 HTTP 200 却只在流里发心跳，一个文本增量都没有。这种情况
 * 用同样的请求参数重试一次（{@link #MAX_ATTEMPTS}）；两次都空才报错，并且错误信息里
 * 必须带上原始帧样本、SSE 事件统计、stop_reason 与实际端点 —— 否则只报一句
 * "模型没有返回任何内容"，事后根本无从判断是网关抽风还是协议不匹配。
 *
 * <h3>思考块（thinking）</h3>
 * DeepSeek 的 Anthropic 兼容端点会<b>间歇性</b>改回"思考块"作答：第一帧
 * {@code content_block_start} 的块类型是 {@code thinking}，后面的
 * {@code content_block_delta} 只有 {@code delta.thinking}、没有 {@code delta.text}。
 *
 * <p>思考内容<b>照收照推</b>（{@link StreamListener#thinking} 一路回调给前端，边收边推，
 * 用户能看见进度），但<b>绝不</b>当正文：它不是网站代码，混进正文只会让站点变垃圾。
 * 如果整条流只有思考、一个字正文都没有（典型是思考撞上 {@code max_tokens}），
 * 那就是确定性失败，{@link #chat} 直接报"思考把输出预算吃光了"，不再重试 ——
 * 重试只会再烧一个满额 token。
 *
 * <p>读流<b>不提前中止</b>：用户要看思考内容，而且 {@code stop_reason} / usage
 * 只有读到尾部才拿得到，提前掐断会让错误信息变瞎。
 */
@Component
public class AnthropicMessagesClient extends AbstractModelClient {

    private static final Logger log = LoggerFactory.getLogger(AnthropicMessagesClient.class);

    /** Anthropic 要求声明 API 版本 */
    private static final String API_VERSION = "2023-06-01";

    /** 相对 base_url 的挂载点，按顺序尝试（只有 404 才继续下一个） */
    private static final List<String> MOUNTS = List.of("", "/anthropic");

    /** 空流最多试几次：第一次 + 重试一次 */
    private static final int MAX_ATTEMPTS = 2;

    /**
     * 已确认可用的挂载点：{@code 归一化的 base_url -> 完整端点}。
     *
     * <p>进程内缓存（{@link ConcurrentHashMap}），确认一次之后后续调用直接复用；
     * 重启后重新探测一次。缓存项只有在"用着用着又变 404"时才会被丢掉重探，
     * 这样换了网关或管理员改了 base_url 也不会一直打死地址。
     */
    private static final Map<String, String> MOUNT_CACHE = new ConcurrentHashMap<>();

    public AnthropicMessagesClient(ObjectMapper mapper) {
        super(mapper);
    }

    @Override
    public Protocol protocol() {
        return Protocol.ANTHROPIC;
    }

    /** 只给测试用：清空挂载点缓存，避免用例之间互相影响 */
    static void forgetMounts() {
        MOUNT_CACHE.clear();
    }

    @Override
    public ChatReply chat(ChatRequest request, String apiKey, StreamListener listener) {
        // 重试用的是"同一份请求参数"：body 只构建一次，两次尝试共用
        ObjectNode body = requestBody(request);

        Map<String, String> headers = new LinkedHashMap<>();
        headers.put("x-api-key", apiKey);
        headers.put("anthropic-version", API_VERSION);

        StreamFacts lastFacts = null;
        int inputTokens = 0;

        for (int attemptNo = 1; attemptNo <= MAX_ATTEMPTS; attemptNo++) {
            Attempt result = attempt(request, headers, body, listener, attemptNo);
            // 空流那次上游也确实收下了 prompt，输入 token 是真的花掉了，一起记账
            inputTokens += result.inputUsage();

            if (!result.text().isBlank()) {
                if (inputTokens <= 0) {
                    inputTokens = estimate(request.system()) + estimate(String.valueOf(request.messages()));
                }
                int outputTokens = result.outputUsage() > 0
                        ? result.outputUsage() : estimate(result.text());
                log.info("[model] Anthropic 协议调用完成 model={} 第 {}/{} 次尝试 endpoint={} in={} out={}"
                                + " 正文={} 字 思考={} 字",
                        request.modelId(), attemptNo, MAX_ATTEMPTS,
                        displayUrl(result.facts().endpoint()), inputTokens, outputTokens,
                        result.text().length(), result.thinking().length());
                // finish_reason / 思考字数一并带出去：适配器要靠它判断"文件块一个都没有"
                // 是不是思考把预算吃光了（两个协议给的是同一套字段）
                return new ChatReply(result.text(), inputTokens, outputTokens,
                        result.facts().stopReason(), result.thinking().length());
            }

            lastFacts = result.facts();

            // 只回了思考、正文一个字都没有（含纯空白）：确定性失败 ——
            // 最典型的是思考把 max_tokens 吃光。用户已经看到了思考内容，但拿不到站点代码，
            // 不重试，直接报可执行的文案。
            if (!result.thinking().isEmpty()) {
                log.warn("[model] Anthropic 端点只回了思考内容（{} 字），不重试"
                                + "（第 {}/{} 次尝试）endpoint={} stop_reason={} output_tokens={}",
                        result.thinking().length(), attemptNo, MAX_ATTEMPTS,
                        displayUrl(lastFacts.endpoint()), lastFacts.stopReasonOrNone(),
                        result.outputUsage());
                throw new ModelCallException(thinkingOnlyMessage(
                        lastFacts, result.thinking().length(), result.outputUsage()));
            }

            log.warn("[model] Anthropic 流里没有任何文本（第 {}/{} 次尝试）endpoint={} 事件={} stop_reason={}",
                    attemptNo, MAX_ATTEMPTS, displayUrl(lastFacts.endpoint()),
                    lastFacts.eventSummary(), lastFacts.stopReasonOrNone());
            if (attemptNo < MAX_ATTEMPTS) {
                log.info("[model] 用同样的请求参数重试一次（第 {}/{} 次尝试）", attemptNo + 1, MAX_ATTEMPTS);
            }
        }

        // 两次都空：把"为什么是空的"全部塞进 message，别只报一句"没返回内容"
        throw new ModelCallException(emptyReplyMessage(lastFacts));
    }

    // ------------------------------------------------------------ 一次尝试

    /**
     * 跑一次完整的流式调用。
     *
     * <p>即使流里一个文本都没有也算"成功返回"（不抛异常），由调用方决定是否重试 ——
     * 空流在协议上是合法的，只是这次没内容而已；"只有思考没有正文"则由
     * {@link #chat} 判定为确定性失败。
     *
     * <p>思考内容会一路通过 {@link StreamListener#thinking} 交给上层，
     * 但它永远不进正文（{@link Attempt#text()}）—— 它不是网站代码。
     *
     * @param attemptNo 第几次尝试（1 开始），只用于错误信息与日志
     */
    private Attempt attempt(
            ChatRequest request, Map<String, String> headers, ObjectNode body,
            StreamListener listener, int attemptNo
    ) {
        StringBuilder content = new StringBuilder();
        StringBuilder thinking = new StringBuilder();
        Frames frames = new Frames();
        Map<String, Integer> eventTypes = new LinkedHashMap<>();
        Map<String, Integer> blockTypes = new LinkedHashMap<>();
        int[] noTextDeltas = {0};
        String[] stopReason = {null};
        int[] usage = {0, 0};
        String[] endpoint = {request.baseUrl()};

        try {
            Resolved resolved = postFirstAvailable(request, request.baseUrl(), headers, body);
            endpoint[0] = resolved.url();
            HttpResponse<InputStream> response = resolved.response();
            if (response.statusCode() >= 300) {
                throw new ModelCallException(describeFailure(response.statusCode(), response.body())
                        + "；端点=" + displayUrl(resolved.url()));
            }
            readSse(response.body(), payload -> {
                frames.add(payload);

                JsonNode node = mapper.readTree(payload);
                String type = node.path("type").asText("");
                eventTypes.merge(type.isEmpty() ? "（无 type 字段）" : type, 1, Integer::sum);

                switch (type) {
                    case "content_block_start" -> {
                        // 块类型很关键：thinking 块的 delta 不带 text，正文永远拼不出来
                        String blockType = node.path("content_block").path("type").asText("");
                        blockTypes.merge(blockType.isEmpty() ? "（无 type）" : blockType,
                                1, Integer::sum);
                    }
                    case "content_block_delta" -> {
                        JsonNode deltaNode = node.path("delta");
                        String delta = deltaNode.path("text").asText("");
                        String thought = deltaNode.path("thinking").asText("");
                        if (!delta.isEmpty()) {
                            content.append(delta);
                            listener.text(delta);
                        } else if (!thought.isEmpty()) {
                            // 思考内容边收边推：用户能看到进度，而且它只是展示，
                            // 不会进正文、更不会写进站点文件
                            thinking.append(thought);
                            listener.thinking(thought);
                        } else {
                            // signature_delta 之类的帧：没有正文也没有思考，只计数
                            noTextDeltas[0]++;
                        }
                    }
                    case "message_start" -> {
                        usage[0] = node.path("message").path("usage").path("input_tokens")
                                .asInt(usage[0]);
                        stopReason[0] = trimToNull(
                                node.path("message").path("stop_reason").asText(""));
                    }
                    case "message_delta" -> {
                        usage[1] = node.path("usage").path("output_tokens").asInt(usage[1]);
                        // 停下来的原因在这里：max_tokens = 撞上长度上限，end_turn = 正常结束
                        String reason = trimToNull(node.path("delta").path("stop_reason").asText(""));
                        if (reason != null) {
                            stopReason[0] = reason;
                        }
                    }
                    case "error" -> throw new ModelCallException("模型返回错误："
                            + node.path("error").path("message").asText(""));
                    default -> {
                        // ping / content_block_stop / message_stop 等
                        // 对取文本没用，但已经记进了 eventTypes，诊断时很有价值
                    }
                }
                return false;
            });
        } catch (ModelCallException e) {
            throw e;
        } catch (Exception e) {
            throw new ModelCallException(
                    "调用模型失败（" + displayUrl(endpoint[0]) + "）：" + describe(e), e);
        }

        return new Attempt(content.toString(), thinking.toString(), usage[0], usage[1],
                new StreamFacts(endpoint[0], eventTypes, blockTypes, stopReason[0],
                        noTextDeltas[0], frames, body.path("max_tokens").asInt(0)));
    }

    /** 请求体只跟 request 有关，重试时可以直接复用 */
    private ObjectNode requestBody(ChatRequest request) {
        ObjectNode body = mapper.createObjectNode();
        body.put("model", request.modelId());
        body.put("stream", true);
        body.put("max_tokens", request.maxTokens() > 0 ? request.maxTokens() : 8192);
        if (request.system() != null && !request.system().isBlank()) {
            body.put("system", request.system());
        }
        // 思考强度：Anthropic 格式是顶层 output_config.effort，<b>只有调用方要求时才发</b>
        // （不给所有请求都塞默认值；不认这个字段的兼容端点会直接 400）
        String effort = trimToNull(request.reasoningEffort());
        if (effort != null) {
            body.putObject("output_config").put("effort", effort);
        }

        ArrayNode messages = body.putArray("messages");
        for (Message message : request.messages()) {
            messages.addObject().put("role", message.role()).put("content", message.content());
        }
        return body;
    }

    // ------------------------------------------------------------ 空内容诊断

    /**
     * 空内容的错误信息。
     *
     * <p>这条 message 会一路冒到日志和前端，所以要能一眼分辨四种情况：
     * <ol>
     *   <li>撞上长度上限（{@code stop_reason=max_tokens}）—— 不是网络问题，拆小需求或调大上限；</li>
     *   <li>上游正常结束（{@code end_turn}）却一个字都没有 —— 兼容层的协议差异，看原始帧；</li>
     *   <li>只来了心跳，连 {@code message_delta} 都没有 —— 网关/兼容层在"假 200"；</li>
     *   <li>一个 {@code data:} 帧都没收到 —— 连接被提前关闭。</li>
     * </ol>
     */
    static String emptyReplyMessage(StreamFacts facts) {
        if (facts == null) {
            return "模型没有返回任何内容：没有可用的诊断信息";
        }
        String reason;
        if ("max_tokens".equals(facts.stopReason())) {
            reason = "上游因长度上限（stop_reason=max_tokens，max_tokens=" + facts.maxTokens()
                    + "）停止，正文一个字都没输出 —— 不是网络问题，把需求拆小或调大 max_tokens 再试";
        } else if ("end_turn".equals(facts.stopReason())) {
            reason = "上游正常结束（stop_reason=end_turn），但整条流没有任何文本增量";
        } else if (facts.stopReason() != null) {
            reason = "上游以 stop_reason=" + facts.stopReason() + " 结束，但整条流没有任何文本增量";
        } else {
            reason = "流已经结束，既没有收到任何文本增量，也没有拿到 stop_reason";
        }

        StringBuilder out = new StringBuilder("模型没有返回任何内容：").append(reason).append("。");
        out.append("端点=").append(displayUrl(facts.endpoint()));
        out.append("；SSE 事件统计=").append(facts.eventSummary());
        out.append("；stop_reason=").append(facts.stopReasonOrNone());
        out.append(facts.blockHint());
        out.append("；上游原始帧样本=")
                .append(facts.frames().isEmpty()
                        ? "（空：一个 data: 帧都没收到）" : facts.frames());
        return out.toString();
    }

    // ------------------------------------------------------------ 只有思考、没有正文

    /**
     * "上游只回了思考内容"的错误信息。
     *
     * <p>最典型的是思考撞上 {@code max_tokens}：整个输出预算都被思考吃光，正文一个字没写。
     * 文案要说清"预算是多少、思考占了多少、下一步该怎么做"，同时把端点、事件统计、
     * 内容块类型、原始帧样本都带上 —— 事后不用再翻日志就能判断是哪一种失败。
     *
     * @param facts         这次流的体检报告
     * @param thinkingChars 收到的思考内容字数（前端已经展示过了）
     * @param outputTokens  上游报的输出 token（0 = 没报）
     */
    static String thinkingOnlyMessage(StreamFacts facts, int thinkingChars, int outputTokens) {
        StringBuilder out = new StringBuilder();
        if ("max_tokens".equals(facts.stopReason())) {
            out.append(thinkingBudgetExhausted(facts.maxTokens(), outputTokens, thinkingChars))
                    .append("。建议：").append(ModelDiagnostics.EFFORT_ADVICE);
        } else if (facts.stopReason() != null) {
            out.append("上游这次只回了思考内容（stop_reason=").append(facts.stopReason())
                    .append("），没有输出正文")
                    .append("；本次思考 ").append(thinkingChars).append(" 字（已在对话里展示，没有写进站点）")
                    .append("。建议：换用 OpenAI 协议的引擎（dsh），或稍后重试");
        } else {
            out.append("上游这次只回了思考内容，流就结束了，没有输出正文")
                    .append("；本次思考 ").append(thinkingChars).append(" 字（已在对话里展示，没有写进站点）")
                    .append("。建议：换用 OpenAI 协议的引擎（dsh），或稍后重试");
        }
        out.append("；端点=").append(displayUrl(facts.endpoint()));
        out.append("；SSE 事件统计=").append(facts.eventSummary());
        out.append("；stop_reason=").append(facts.stopReasonOrNone());
        out.append(facts.blockHint());
        out.append("；上游原始帧样本=")
                .append(facts.frames().isEmpty()
                        ? "（空：一个 data: 帧都没收到）" : facts.frames());
        return out.toString();
    }

    /**
     * 一次流的"体检报告"。
     *
     * @param endpoint     实际打的端点
     * @param eventTypes   事件类型 → 次数（按第一次出现的顺序）
     * @param blockTypes   内容块类型 → 次数（{@code text} / {@code thinking} / ...）
     * @param stopReason   {@code message_delta} 里的停止原因，可能为 null
     * @param noTextDeltas 没有 {@code text} 也没有 {@code thinking} 的 {@code content_block_delta} 个数
     * @param frames       原始帧样本
     * @param maxTokens    这次请求声明的输出上限
     */
    record StreamFacts(
            String endpoint,
            Map<String, Integer> eventTypes,
            Map<String, Integer> blockTypes,
            String stopReason,
            int noTextDeltas,
            Frames frames,
            int maxTokens
    ) {
        /** 形如 {@code message_start×1, ping×3, message_stop×1} */
        String eventSummary() {
            return summary(eventTypes, "（一个 data: 帧都没收到）");
        }

        String stopReasonOrNone() {
            return stopReason == null ? "（无）" : stopReason;
        }

        /**
         * 这块只有"delta 来了却拼不出正文"时才有意义。
         *
         * <p>线上真实案例：DeepSeek 的 Anthropic 端点改回 {@code thinking} 块作答，
         * 一口气发了 16385 个 delta，正文一个字符都没有。
         * 光看事件统计会以为"delta 都在啊怎么会没有文本"，所以把块类型也带上。
         */
        String blockHint() {
            if (blockTypes == null || blockTypes.isEmpty()) {
                return "";
            }
            StringBuilder out = new StringBuilder("；内容块类型=")
                    .append(summary(blockTypes, "（没收到 content_block_start）"));
            if (noTextDeltas > 0) {
                out.append("，其中 ").append(noTextDeltas)
                        .append(" 个 content_block_delta 既没有 text 也没有 thinking");
            }
            if (blockTypes.containsKey("thinking")) {
                out.append("（上游发过思考内容）");
            }
            return out.toString();
        }
    }

    /** {@code {a=1, b=2}} → {@code a×1, b×2}；空表用 {@code fallback} */
    private static String summary(Map<String, Integer> counts, String fallback) {
        if (counts == null || counts.isEmpty()) {
            return fallback;
        }
        StringBuilder out = new StringBuilder();
        counts.forEach((type, count) -> {
            if (out.length() > 0) {
                out.append(", ");
            }
            out.append(type).append('×').append(count);
        });
        return out.toString();
    }

    /**
     * 一次尝试的结果。
     *
     * @param text        正文，空串表示"流结束了但一个字都没有"
     * @param thinking    思考内容（只用于展示，绝不写进站点）
     * @param inputUsage  上游在 {@code message_start} 里报的输入 token（0 = 没报）
     * @param outputUsage 上游在 {@code message_delta} 里报的输出 token（0 = 没报）
     * @param facts       诊断信息
     */
    private record Attempt(
            String text, String thinking, int inputUsage, int outputUsage, StreamFacts facts
    ) {
    }

    // ------------------------------------------------------------ 挂载点

    /**
     * 定位本次调用真正该打的端点，返回响应。
     *
     * <p>先用缓存里"已经确认可用"的挂载点；没缓存才按顺序探测，404 视为挂载点不存在。
     * 探测成功的地址写回缓存，下一次调用就不再白打 404。
     */
    private Resolved postFirstAvailable(
            ChatRequest request, String baseUrl, Map<String, String> headers, ObjectNode body
    ) throws Exception {
        String key = cacheKey(baseUrl);

        String cached = MOUNT_CACHE.get(key);
        if (cached != null) {
            HttpResponse<InputStream> response = postJson(cached, headers, body, request);
            if (response.statusCode() != 404) {
                return new Resolved(response, cached);
            }
            // 缓存的挂载点失效了（换了网关 / 改了配置）：丢掉重探，别一直打死地址
            MOUNT_CACHE.remove(key, cached);
            response.body().readAllBytes();
            log.warn("[model] 缓存的 Anthropic 端点 {} 返回 404，重新探测挂载点", displayUrl(cached));
        }

        List<String> candidates = candidates(baseUrl);
        for (int i = 0; i < candidates.size(); i++) {
            String url = candidates.get(i);
            HttpResponse<InputStream> response = postJson(url, headers, body, request);
            if (response.statusCode() != 404) {
                if (MOUNT_CACHE.put(key, url) == null) {
                    log.info("[model] Anthropic 挂载点确认：{}（后续调用直接复用，不再回退）",
                            displayUrl(url));
                }
                return new Resolved(response, url);
            }
            if (i == candidates.size() - 1) {
                // 最后一个候选也 404：把响应交给调用方统一抛出可读错误，不缓存死地址
                return new Resolved(response, url);
            }
            log.warn("[model] {} 返回 404，改试下一个 Anthropic 挂载点", displayUrl(url));
            response.body().readAllBytes();
        }
        throw new IllegalStateException("没有可用的 Anthropic 挂载点：" + candidates);
    }

    /** 一次成功的"地址 + 响应"配对 */
    private record Resolved(HttpResponse<InputStream> response, String url) {
    }

    /** 缓存键：去掉首尾空白与结尾斜杠，让 {@code base/} 与 {@code base} 命中同一条 */
    private static String cacheKey(String baseUrl) {
        return normalize(baseUrl);
    }

    private static String normalize(String baseUrl) {
        String base = baseUrl == null ? "" : baseUrl.trim();
        while (base.endsWith("/")) {
            base = base.substring(0, base.length() - 1);
        }
        return base;
    }

    /** 本次调用要尝试的端点列表（去重后按优先级排列） */
    static List<String> candidates(String baseUrl) {
        String base = normalize(baseUrl);
        // 管理员把完整端点贴进来时直接用
        if (base.endsWith("/messages")) {
            return List.of(base);
        }
        List<String> urls = new ArrayList<>();
        for (String mount : MOUNTS) {
            // base_url 里已经带了这个挂载点就不重复拼
            if (mount.isEmpty() || !base.endsWith(mount)) {
                urls.add(base + mount + "/messages");
            }
        }
        return urls;
    }

    /** 空串归一成 null：Anthropic 的 {@code stop_reason} 在流没结束时是 null */
    private static String trimToNull(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        return value.trim();
    }
}
