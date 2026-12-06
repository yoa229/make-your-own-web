package com.loom.agent.adapter;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.nio.file.Path;
import java.util.Locale;
import java.util.function.IntConsumer;

/**
 * 把 harness 的一行输出翻译成前端事件。
 *
 * <h3>为什么要有这个类</h3>
 * harness 的输出格式各不相同，但前端只认三种东西：状态、工具卡片、正文增量。
 * 这里做的是<b>尽力而为</b>的解析：
 * <ul>
 *   <li>能认出 {@code claude --output-format stream-json} 的行 → 拆成
 *       thinking / text / tool_use，<b>每条 assistant 消息各报一次 usage</b>；</li>
 *   <li>认不出的 JSON（例如 {@code {"type":"result"}}）→ 只取用量（整轮的累计值，
 *       作为"没有逐轮 usage"时的兜底）；</li>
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
         * <p>和 {@link #text} 分开是为了让上层能区分"解析出来的 assistant 正文"与
         * "认不出的原文"。<b>但两者都可能是真正的回答</b>：{@code claude} 吐 stream-json
         * 走 {@link #text}，{@code dsh} 这类纯文本 harness 的整段正文都走这里。
         * 所以上层判"它说没说话"时两条通道都要认（见 {@code CliAgentAdapter#sawReply()}），
         * 只是 raw 这条路要额外要求输出足够长 —— 否则一行作业标记也会被当成回答。
         *
         * <p>默认实现并入 {@code text}，老的实现与测试不用改。
         */
        default void raw(String line) {
            text(line);
        }

        void tool(String kind, String title, String detail);

        /**
         * <b>一次模型调用</b>的用量：{@code assistant} 消息里的 {@code message.usage}。
         *
         * <p>claude 的 stream-json 里每个 turn 都是一条 {@code assistant} 消息，各自带着
         * 自己的 usage —— 这是"上下文现在多大"的<b>实时</b>来源，一轮跑下来会回调很多次。
         * 实现方按"这一次调用"对待它（后一次覆盖前一次），不要在这里累加。
         */
        void usage(int totalTokens);

        /**
         * 整轮运行的用量：{@code result} 行里的 {@code usage}。
         *
         * <p>它只在<b>一次逐轮 usage 都没拿到</b>时才该被采纳：claude 的 {@code result}
         * 给的是整轮所有 turn 的<b>总和</b>，拿它当"最近一次调用的上下文"会大出一截。
         * 它真正的用途是兜底 —— {@code dsh} 这类输出里没有逐轮 usage，
         * 结尾这一次就是唯一能拿到的真实数字。
         *
         * <p>默认实现并入 {@link #usage}：不区分两者的实现（例如测试里的记录器）行为不变。
         */
        default void runUsage(int totalTokens) {
            usage(totalTokens);
        }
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
            case "assistant" -> assistant(node.path("message"), listener);
            case "result" -> result(node, listener);
            default -> {
                // system / user / stream_event …… 都不需要给用户看
            }
        }
    }

    /** 一条 assistant 消息：正文 / 思考 / 工具块，外加它自己那一次的 usage */
    private void assistant(JsonNode message, Listener listener) {
        // ★ 每个 turn 报一次用量 —— 不能攒到结尾（见 Listener#usage）
        usage(message.path("usage"), listener::usage);

        JsonNode content = message.path("content");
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
        // 整轮的总用量：只是兜底，别覆盖逐轮拿到的"最近一次调用"
        usage(node.path("usage"), listener::runUsage);
    }

    /**
     * 从一个 usage 节点算出"这一次调用"的 token 数。
     *
     * <p>为什么要加 {@code cache_*} 两项：Anthropic 把命中缓存的提示词单列在
     * {@code cache_creation_input_tokens} / {@code cache_read_input_tokens} 里，
     * 它们同样是<b>这一次塞进模型</b>的内容。只算 {@code input_tokens} 会低估一个数量级
     * —— 带缓存的 prompt 绝大部分落在 {@code cache_read} 上。
     *
     * <p>拿不到（字段不存在 / 全 0 / 大到装不进 int）就<b>什么都不回调</b>：
     * 宁可让界面停在上一轮的真实值，也不要报一个编出来的 0。
     */
    private static void usage(JsonNode usage, IntConsumer emit) {
        if (usage == null || usage.isMissingNode()) {
            return;
        }
        long total = usage.path("input_tokens").asLong(0)
                + usage.path("output_tokens").asLong(0)
                + usage.path("cache_creation_input_tokens").asLong(0)
                + usage.path("cache_read_input_tokens").asLong(0);
        if (total > 0 && total <= Integer.MAX_VALUE) {
            emit.accept((int) total);
        }
    }

    private static String clip(String text) {
        return text.length() <= MAX_LINE_CHARS ? text : text.substring(0, MAX_LINE_CHARS) + "…";
    }
}
