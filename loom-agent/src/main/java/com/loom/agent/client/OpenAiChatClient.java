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
import java.util.Map;

/**
 * OpenAI Chat Completions 协议。
 *
 * <p>DeepSeek、通义千问（兼容模式）、OpenAI 官方都走这个协议，差别只在 Base URL 与模型名。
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

        ArrayNode messages = body.putArray("messages");
        if (request.system() != null && !request.system().isBlank()) {
            messages.addObject().put("role", "system").put("content", request.system());
        }
        for (Message message : request.messages()) {
            messages.addObject().put("role", message.role()).put("content", message.content());
        }

        Map<String, String> headers = new LinkedHashMap<>();
        headers.put("Authorization", "Bearer " + apiKey);

        StringBuilder content = new StringBuilder();
        // 推理型模型（DeepSeek 等）会把中间思考放在 reasoning_content 里。
        // 它<b>只用于展示</b>：一路回调给前端，绝不拼进正文、绝不写进站点文件。
        StringBuilder reasoning = new StringBuilder();
        int[] usage = {0, 0};
        String[] finishReason = {null};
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

        // 只有思考、没有正文（含纯空白）：确定性失败（最典型的是思考把 max_tokens 吃光）。
        // 思考内容已经实时推给用户了，但它不能当正文用 —— 直接把可执行的原因抛上去。
        if (text.isBlank() && !thinking.isEmpty()) {
            log.warn("[model] OpenAI 端点只回了推理内容（{} 字），不重试 model={} finish_reason={} out={}",
                    thinking.length(), request.modelId(),
                    finishReason[0] == null ? "（无）" : finishReason[0], usage[1]);
            StringBuilder message = new StringBuilder();
            if ("length".equals(finishReason[0]) || "max_tokens".equals(finishReason[0])) {
                message.append(thinkingBudgetExhausted(request.maxTokens(), usage[1], thinking.length()))
                        .append("。建议：把需求拆小一点，或换用不产生思考内容的模型后重试");
            } else {
                message.append("上游这次只回了思考内容，没有输出正文（finish_reason=")
                        .append(finishReason[0] == null ? "（无）" : finishReason[0]).append("）")
                        .append("；本次思考 ").append(thinking.length())
                        .append(" 字（已在对话里展示，没有写进站点）")
                        .append("。建议：稍后重试，或换一个不产生思考内容的模型");
            }
            message.append("；端点=").append(displayUrl(url));
            message.append("；上游原始帧样本=").append(samples);
            throw new ModelCallException(message.toString());
        }
        if (text.isBlank()) {
            throw new ModelCallException("模型返回了空内容。端点=" + displayUrl(url)
                    + "；上游原始帧样本：" + samples);
        }
        int inputTokens = usage[0] > 0 ? usage[0] : estimate(request.system()) + estimate(String.valueOf(request.messages()));
        int outputTokens = usage[1] > 0 ? usage[1] : estimate(text);
        log.info("[model] OpenAI 协议调用完成 model={} in={} out={} 正文={} 字 思考={} 字",
                request.modelId(), inputTokens, outputTokens, text.length(), thinking.length());
        return new ChatReply(text, inputTokens, outputTokens);
    }

    /** 空串归一成 null */
    private static String trimToNull(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        return value.trim();
    }
}
