package com.loom.agent.adapter;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.nio.file.Path;
import java.util.Locale;

/**
 * 把 harness 的一行输出翻译成前端事件。
 *
 * <h3>为什么要有这个类</h3>
 * harness 的输出格式各不相同，但前端只认三种东西：状态、工具卡片、正文增量。
 * 这里做的是<b>尽力而为</b>的解析：
 * <ul>
 *   <li>能认出 {@code claude --output-format stream-json} 的行 → 拆成 thinking / text / tool_use；</li>
 *   <li>认不出的 JSON（例如 {@code {"type":"result"}}）→ 只取用量；</li>
 *   <li>压根不是 JSON 的行 → 原样当正文推给前端（"让它自己说话"），
 *       否则用户只会看到一条沉默的进度条，无法判断它是不是卡住了。</li>
 * </ul>
 *
 * <p>{@code system/thinking_tokens} 这类"思考进度心跳"是<b>丢弃</b>的：
 * claude 一次运行能刷几千行，全推给浏览器只会把 SSE 打满、把页面卡死。
 */
final class HarnessOutputParser {

    private static final ObjectMapper JSON = new ObjectMapper();

    /** 单行最多推多少字，避免一行大病把 SSE 撑爆 */
    private static final int MAX_LINE_CHARS = 2000;

    /** 解析结果往哪儿去 */
    interface Listener {
        void thinking(String text);

        /** harness 正文（从 stream-json 的 assistant text 块解析出来的） */
        void text(String text);

        /**
         * 认不出的原文（非 JSON 行、解析失败的 JSON）。
         *
         * <p>和 {@link #text} 分开是为了让上层能区分"它真的回了一段话"与
         * "它只是往 stdout 里打了点东西" —— 后者不该被当成对话轮的回复。
         * 默认实现并入 {@code text}，老的实现与测试不用改。
         */
        default void raw(String line) {
            text(line);
        }

        void tool(String kind, String title, String detail);

        void usage(int totalTokens);
    }

    void line(String raw, Listener listener) {
        if (raw == null) {
            return;
        }
        String line = raw.strip();
        if (line.isEmpty()) {
            return;
        }
        if (!line.startsWith("{")) {
            listener.raw(clip(line) + "\n");
            return;
        }
        JsonNode node;
        try {
            node = JSON.readTree(line);
        } catch (Exception e) {
            listener.raw(clip(line) + "\n");
            return;
        }
        String type = node.path("type").asText("");
        switch (type) {
            case "assistant" -> assistant(node.path("message").path("content"), listener);
            case "result" -> result(node, listener);
            default -> {
                // system / user / stream_event …… 都不需要给用户看
            }
        }
    }

    private void assistant(JsonNode content, Listener listener) {
        if (!content.isArray()) {
            return;
        }
        for (JsonNode block : content) {
            String blockType = block.path("type").asText("");
            switch (blockType) {
                case "thinking" -> {
                    String thinking = block.path("thinking").asText("");
                    if (!thinking.isBlank()) {
                        listener.thinking(thinking);
                    }
                }
                case "text" -> {
                    String text = block.path("text").asText("");
                    if (!text.isBlank()) {
                        listener.text(text.endsWith("\n") ? text : text + "\n");
                    }
                }
                case "tool_use" -> toolUse(block, listener);
                default -> {
                }
            }
        }
    }

    private void toolUse(JsonNode block, Listener listener) {
        String name = block.path("name").asText("");
        String lower = name.toLowerCase(Locale.ROOT);
        String detail = describe(block.path("input"));
        if (lower.contains("write") || lower.contains("edit") || lower.contains("notebook")) {
            listener.tool("write", "harness 写入文件", detail);
        } else if (lower.contains("read") || lower.contains("glob") || lower.contains("grep")) {
            listener.tool("read", "harness 读取", detail);
        } else if (lower.contains("bash") || lower.contains("power") || lower.contains("shell")
                || lower.contains("terminal")) {
            listener.tool("run", "harness 执行命令", detail);
        } else {
            listener.tool("check", name.isBlank() ? "harness 工具调用" : name, detail);
        }
    }

    /** 只展示文件名/命令首行，<b>不</b>把服务器的绝对路径推到前端 */
    private String describe(JsonNode input) {
        if (input == null || input.isMissingNode()) {
            return "";
        }
        String path = input.path("file_path").asText("");
        if (!path.isBlank()) {
            return fileName(path);
        }
        String command = input.path("command").asText("");
        if (!command.isBlank()) {
            return clip(command.lines().findFirst().orElse(command));
        }
        String pattern = input.path("pattern").asText("");
        if (!pattern.isBlank()) {
            return clip(pattern);
        }
        return "";
    }

    private static String fileName(String path) {
        try {
            Path name = Path.of(path).getFileName();
            return name == null ? clip(path) : name.toString();
        } catch (RuntimeException e) {
            return clip(path);
        }
    }

    private void result(JsonNode node, Listener listener) {
        long input = node.path("usage").path("input_tokens").asLong(0);
        long output = node.path("usage").path("output_tokens").asLong(0);
        long total = input + output;
        if (total > 0 && total <= Integer.MAX_VALUE) {
            listener.usage((int) total);
        }
    }

    private static String clip(String text) {
        return text.length() <= MAX_LINE_CHARS ? text : text.substring(0, MAX_LINE_CHARS) + "…";
    }
}
