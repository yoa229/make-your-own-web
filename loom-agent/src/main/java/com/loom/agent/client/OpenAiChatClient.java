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
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * OpenAI Chat Completions 协议。
 *
 * <p>DeepSeek、通义千问（兼容模式）、OpenAI 官方都走这个协议，差别只在 Base URL 与模型名。
 *
 * <h3>工具调用（tool calls）</h3>
 * 请求体里 {@code tools: [{type:"function", function:{name, description, parameters}}]}
 * 加 {@code tool_choice: "auto"}；流里 {@code choices[0].delta.tool_calls[i]} 按 {@code index}
 * 分片到达 —— {@code function.arguments} 是<b>字符串分片</b>，必须拼完整才能 {@code JSON.parse}
 * （实测 DeepSeek 会把一个 {} 切成十几片，中途解析只会得到残缺 JSON）。
 * <p>{@code finish_reason="tool_calls"} 表示这一轮模型在要工具；回灌格式是
 * {@code {role:"assistant", tool_calls:[...]}} + 每个工具一条 {@code {role:"tool", tool_call_id, content}}。
 */
@Component
public class OpenAiChatClient extends AbstractModelClient {

    private static final Logger log = LoggerFactory.getLogger(OpenAiChatClient.class);

    public OpenAiChatClient(ObjectMapper mapper) {
        super(mapper);
    }

    @Override
    public Protocol protocol() {
        return Protocol.OPENAI;
    }

    /**
     * OpenAI 兼容协议的端点：{@code {baseUrl}/chat/completions}。
     * <p>所有供应商（DeepSeek / 通义 / OpenAI 官方）的挂载点都一样，
     * 差别只在 Base URL 里的版本前缀（{@code /v1}）与模型名。
     * 管理员把完整端点贴进 base_url 也能用。
     */
    static String endpoint(String baseUrl) {
        String base = baseUrl == null ? "" : baseUrl.trim();
        while (base.endsWith("/")) {
            base = base.substring(0, base.length() - 1);
        }
        return base.endsWith("/chat/completions") ? base : base + "/chat/completions";
    }

    @Override
    public ChatReply chat(ChatRequest request, String apiKey, StreamListener listener) {
        String url = endpoint(request.baseUrl());

        ObjectNode body = mapper.createObjectNode();
        body.put("model", request.modelId());
        body.put("stream", true);
        if (request.maxTokens() > 0) {
            body.put("max_tokens", request.maxTokens());
        }
        // 思考强度：<b>只有调用方明确要求时才发</b>。
        // 不给所有请求都塞一个默认值 —— 别的调用方（例如只关心正文的路径）不该被
        // 我们替它做这个决定；而且有些 OpenAI 兼容上游不认这个参数，塞了会直接 400。
        String effort = trimToNull(request.reasoningEffort());
        if (effort != null) {
            body.put("reasoning_effort", effort);
        }

        // 工具：只有调用方给了才发。<b>不发空数组</b> —— 有兼容端点不认 tools 字段，
        // 一个空列表对它来说和"不认识的参数"一样，会直接 400。
        if (request.hasTools()) {
            ArrayNode tools = body.putArray("tools");
            for (ToolSpec spec : request.tools()) {
                ObjectNode node = tools.addObject();
                node.put("type", "function");
                ObjectNode function = node.putObject("function");
                function.put("name", spec.name());
                function.put("description", spec.description());
                function.set("parameters", mapper.valueToTree(spec.parameters()));
            }
            // auto：让模型自己决定要不要调工具、调哪个 —— 我们不给它指定
            body.put("tool_choice", "auto");
        }

        ArrayNode messages = body.putArray("messages");
        if (request.system() != null && !request.system().isBlank()) {
            messages.addObject().put("role", "system").put("content", request.system());
        }
        for (Message message : request.messages()) {
            writeMessage(messages, message);
        }

        Map<String, String> headers = new LinkedHashMap<>();
        headers.put("Authorization", "Bearer " + apiKey);

        StringBuilder content = new StringBuilder();
        // 推理型模型（DeepSeek 等）会把中间思考放在 reasoning_content 里。
        // 它<b>只用于展示</b>：一路回调给前端，绝不拼进正文、绝不写进站点文件。
        StringBuilder reasoning = new StringBuilder();
        int[] usage = {0, 0};
        String[] finishReason = {null};
        // 工具调用按 index 分片到达：名字在前几片、arguments 在后续分片里被切开
        ToolCallAccumulator toolCalls = new ToolCallAccumulator();
        // 解析失败时把上游原始帧留下来，便于定位协议差异（不同供应商的字段名并不完全一致）
        Frames samples = new Frames();

        try {
            HttpResponse<InputStream> response = postJson(url, headers, body, request);
            if (response.statusCode() >= 300) {
                throw new ModelCallException(describeFailure(response.statusCode(), response.body())
                        + "；端点=" + displayUrl(url));
            }
            readSse(response.body(), payload -> {
                if ("[DONE]".equals(payload)) {
                    return true;
                }
                samples.add(payload);
                JsonNode node = mapper.readTree(payload);
                JsonNode choices = node.path("choices");
                if (choices.isArray() && !choices.isEmpty()) {
                    JsonNode choice = choices.get(0);
                    JsonNode delta = choice.path("delta");
                    String piece = delta.path("content").asText("");
                    if (!piece.isEmpty()) {
                        content.append(piece);
                        listener.text(piece);
                    }
                    // 边收边推：用户看得见"它在想什么"，也不会觉得卡了几十秒
                    String thought = delta.path("reasoning_content").asText("");
                    if (!thought.isEmpty()) {
                        reasoning.append(thought);
                        listener.thinking(thought);
                    }
                    collectToolCalls(delta.path("tool_calls"), toolCalls);
                    String reason = trimToNull(choice.path("finish_reason").asText(""));
                    if (reason != null) {
                        finishReason[0] = reason;
                    }
                }
                JsonNode usageNode = node.path("usage");
                if (!usageNode.isMissingNode() && !usageNode.isNull()) {
                    usage[0] = usageNode.path("prompt_tokens").asInt(usage[0]);
                    usage[1] = usageNode.path("completion_tokens").asInt(usage[1]);
                }
                return false;
            });
        } catch (ModelCallException e) {
            throw e;
        } catch (Exception e) {
            throw new ModelCallException("调用模型失败：" + describe(e), e);
        }

        String text = content.toString();
        String thinking = reasoning.toString();
        List<ToolCall> calls = toolCalls.finish();

        // 只有思考、没有正文（含纯空白）<b>且没有工具调用</b>：
        // 确定性失败（最典型的是思考把 max_tokens 吃光）。思考内容已经实时推给用户了，
        // 但它不能当正文用 —— 直接把可执行的原因抛上去。
        // ★ 有工具调用时必须放过：拿工具的那一轮正文天然可能是空的。
        if (text.isBlank() && !thinking.isEmpty() && calls.isEmpty()) {
            log.warn("[model] OpenAI 端点只回了推理内容（{} 字），不重试 model={} finish_reason={} out={}",
                    thinking.length(), request.modelId(),
                    finishReason[0] == null ? "（无）" : finishReason[0], usage[1]);
            StringBuilder message = new StringBuilder();
            if (ModelDiagnostics.stoppedByLength(finishReason[0])) {
                message.append(thinkingBudgetExhausted(request.maxTokens(), usage[1], thinking.length()))
                        .append("。建议：").append(ModelDiagnostics.EFFORT_ADVICE);
            } else {
                message.append("上游这次只回了思考内容，没有输出正文（finish_reason=")
                        .append(finishReason[0] == null ? "（无）" : finishReason[0]).append("）")
                        .append("；本次思考 ").append(thinking.length())
                        .append(" 字（已在对话里展示，没有写进站点）")
                        .append("。建议：").append(ModelDiagnostics.EFFORT_ADVICE);
            }
            message.append("；端点=").append(displayUrl(url));
            message.append("；上游原始帧样本=").append(samples);
            throw new ModelCallException(message.toString());
        }
        if (text.isBlank() && calls.isEmpty()) {
            throw new ModelCallException("模型返回了空内容。端点=" + displayUrl(url)
                    + "；上游原始帧样本：" + samples);
        }
        int inputTokens = usage[0] > 0 ? usage[0] : estimate(request.system()) + estimate(String.valueOf(request.messages()));
        int outputTokens = usage[1] > 0 ? usage[1] : estimate(text) + argumentsChars(calls);
        if (ModelDiagnostics.stoppedByLength(finishReason[0]) && !thinking.isEmpty()) {
            // 正文没写完 + 思考占了一大截 = 这次虽然产出了些文字，但预算几乎都花在思考上。
            // 记一条 WARN：适配器会把"零文件块 + 这个原因"拼成可执行的错误文案
            log.warn("[model] OpenAI 端点因输出上限停止 model={} finish_reason={} 正文={} 字 思考={} 字 out={}",
                    request.modelId(), finishReason[0], text.length(), thinking.length(), usage[1]);
        }
        log.info("[model] OpenAI 协议调用完成 model={} in={} out={} 正文={} 字 思考={} 字",
                request.modelId(), inputTokens, outputTokens, text.length(), thinking.length());
        // finish_reason / 思考字数 / 工具调用一并带出去：适配器要靠它们判断
        // "一个文件块都没有"是不是思考把预算吃光了，以及这一轮要不要执行工具
        return new ChatReply(text, inputTokens, outputTokens, finishReason[0], thinking.length(), calls);
    }

    /**
     * 把一条协议无关的消息写成 OpenAI 的报文形状。
     *
     * <p>三种形态分别对应：
     * <ul>
     *   <li>带工具调用的 assistant：{@code {role:"assistant", tool_calls:[…]}}
     *       （正文为空时<b>不写 content</b>：部分兼容端点把 {@code content:""} 当成
     *       "一条空消息"，会回 400）；</li>
     *   <li>工具结果：{@code {role:"tool", tool_call_id, content}}；</li>
     *   <li>其余：{@code {role, content}}。</li>
     * </ul>
     *
     * <h3>带图的消息：{@code content} 从字符串变成<b>块数组</b></h3>
     * <pre>
     *   "content": [
     *     {"type": "text", "text": "图里有什么？"},
     *     {"type": "image_url", "image_url": {"url": "data:image/png;base64,...", "detail": "auto"}}
     *   ]
     * </pre>
     * 这是厂商文档规定的形状：<b>带图就必须用数组</b>，字符串里塞不下图片。
     *
     * <p><b>{@code detail} 怎么选</b>：一张图用 {@code auto}（文档说它当前等价于
     * {@code original}，也就是保留原图，识别效果最好）；<b>两张及以上降成 {@code low}</b>
     * —— 每张图的 token 上限是 1024，4 张就是 4096，已经顶得上一大段提示词了；
     * {@code low} 会先把图缩到 512×512，多图场景（参考图、风格图、"按这几张的配色来"）
     * 要的是整体印象，不是某个角落的像素，用更低的成本换同样够用的信息。
     * 只有一张时用户通常是在问细节（"图里写了什么字"），那一张就别省。
     *
     * <p>形状的分支只有一处：{@link #writeContent}。三种消息形态其余部分完全不变，
     * 所以"无附件的普通消息"走出来的报文与加图片之前<b>一字不差</b>。
     */
    private static void writeMessage(ArrayNode messages, Message message) {
        ObjectNode node = messages.addObject();
        node.put("role", message.role());
        if (message.hasToolCalls()) {
            if (!message.content().isBlank()) {
                node.put("content", message.content());
            }
            ArrayNode calls = node.putArray("tool_calls");
            for (ToolCall call : message.toolCalls()) {
                ObjectNode item = calls.addObject();
                item.put("id", call.id());
                item.put("type", "function");
                ObjectNode function = item.putObject("function");
                function.put("name", call.name());
                // arguments 是<b>字符串</b>（不是对象）：OpenAI 的约定就是"JSON 文本"
                function.put("arguments", call.arguments());
            }
        } else if (message.isToolResult()) {
            node.put("tool_call_id", message.toolCallId());
            writeContent(node, message);
        } else {
            writeContent(node, message);
        }
    }

    /**
     * 写 {@code content}：没有图就是普通字符串，有图就是 {@code [text?, image_url...]}。
     *
     * <p>用的是 {@link Message#effectiveImages()} 而不是 {@code message.images()}：
     * {@code assistant} 上的图片在这里被<b>物理丢掉</b>（厂商对 assistant 带图直接 400，
     * 而 assistant 回灌历史是我们每轮都在做的事）。这不是"信任调用方"，是最后一道闸。
     */
    private static void writeContent(ObjectNode node, Message message) {
        List<ImagePart> images = message.effectiveImages();
        if (images.isEmpty()) {
            node.put("content", message.content());
            return;
        }
        ArrayNode blocks = node.putArray("content");
        if (!message.content().isBlank()) {
            blocks.addObject().put("type", "text").put("text", message.content());
        }
        // 多图降档：见 writeMessage 的说明
        String detail = images.size() >= 2 ? "low" : "auto";
        for (ImagePart image : images) {
            ObjectNode block = blocks.addObject();
            block.put("type", "image_url");
            ObjectNode url = block.putObject("image_url");
            url.put("url", image.dataUrl());
            url.put("detail", detail);
        }
    }

    /**
     * 累积这一帧里的 {@code delta.tool_calls}。
     *
     * <p>形状是 {@code delta.tool_calls:[{index, id?, function:{name?, arguments?}}]}：
     * 第一片通常带 {@code index/id/name}，后面的片只带 {@code arguments} 的一小段。
     * 所以必须<b>按 index 分槽累积</b>，不能按到达顺序拼 —— 一次要调用多个工具时，
     * 两路的 arguments 会交错到达。
     */
    private static void collectToolCalls(JsonNode toolCalls, ToolCallAccumulator accumulator) {
        if (toolCalls == null || !toolCalls.isArray()) {
            return;
        }
        for (JsonNode chunk : toolCalls) {
            ToolCallAccumulator.Builder slot = accumulator.at(chunk.path("index").asInt(0));
            slot.id(chunk.path("id").asText(""));
            JsonNode function = chunk.path("function");
            slot.name(function.path("name").asText(""));
            slot.arguments(function.path("arguments").asText(""));
        }
    }

    /** 工具调用的参数总字数：拿不到 usage 时用它估算输出 token */
    private static int argumentsChars(List<ToolCall> calls) {
        int chars = 0;
        for (ToolCall call : calls) {
            chars += call.arguments().length() + call.name().length();
        }
        return chars;
    }

    /** 空串归一成 null */
    private static String trimToNull(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        return value.trim();
    }
}
