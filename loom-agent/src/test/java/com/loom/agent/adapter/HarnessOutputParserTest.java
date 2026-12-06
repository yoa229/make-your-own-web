package com.loom.agent.adapter;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * harness 输出的翻译层。
 *
 * <p>{@code claude --output-format stream-json} 的行格式在这里钉住：
 * 能解析的就拆成 thinking / 正文 / tool_use，解析不了的原样当正文推给前端
 * —— 用户看得见它在干活，比一条沉默的进度条强得多。
 */
class HarnessOutputParserTest {

    private final HarnessOutputParser parser = new HarnessOutputParser();
    private final Recorder recorder = new Recorder();

    @Test
    @DisplayName("assistant 行：拆出 thinking / text / tool_use")
    void parsesAssistantBlocks() {
        parser.line("""
                {"type":"assistant","message":{"content":[
                  {"type":"thinking","thinking":"先看看现有文件"},
                  {"type":"text","text":"我来加一个标题"},
                  {"type":"tool_use","name":"Write","input":{"file_path":"D:/data/ws/site_1/public/index.html"}}
                ]}}""", recorder);

        assertThat(recorder.thoughts).containsExactly("先看看现有文件");
        assertThat(recorder.texts).anyMatch(text -> text.contains("我来加一个标题"));
        assertThat(recorder.tools).anyMatch(tool -> tool.startsWith("write|harness 写入文件|index.html"));

        // ★ 只回文件名，不回服务器绝对路径
        assertThat(recorder.tools).noneMatch(tool -> tool.contains("D:/data/ws"));
    }

    @Test
    @DisplayName("result 行：上报整轮用量（兜底通道，dsh 这类没有逐轮 usage 的输出用它）")
    void parsesUsage() {
        parser.line("""
                {"type":"result","subtype":"success","usage":{"input_tokens":120,"output_tokens":30}}""",
                recorder);
        assertThat(recorder.usage).containsExactly(150);
        assertThat(recorder.runTotals)
                .as("result 走的是「整轮累计」通道，实现方可以只在前者缺失时采纳它")
                .containsExactly(150);
    }

    @Test
    @DisplayName("★ 每条 assistant 消息的 usage 都回调（两个 turn = 两次），cache_* 也算进上下文")
    void reportsUsageForEachAssistantMessage() {
        parser.line(assistantWithUsage("turn one", 10, 3000, 110), recorder);
        parser.line(assistantWithUsage("turn two", 20, 3200, 180), recorder);

        // 3120 = input 10 + cache_read 3000 + output 110：命中缓存的提示词同样是
        // "这一次塞进模型"的内容，只算 input_tokens 会把上下文低估一个数量级
        assertThat(recorder.usage).containsExactly(3_120, 3_400);
        assertThat(recorder.runTotals)
                .as("逐轮用量不进「整轮」通道")
                .isEmpty();
    }

    @Test
    @DisplayName("assistant 消息没带 usage（或全 0）时不回调，别报一个编出来的 0")
    void ignoresAssistantWithoutUsage() {
        parser.line("""
                {"type":"assistant","message":{"content":[{"type":"text","text":"hi"}]}}""", recorder);
        parser.line("""
                {"type":"assistant","message":{"content":[],"usage":{"input_tokens":0,"output_tokens":0}}}""",
                recorder);

        assertThat(recorder.usage).isEmpty();
    }

    private static String assistantWithUsage(String text, int input, int cacheRead, int output) {
        return "{\"type\":\"assistant\",\"message\":{\"content\":[{\"type\":\"text\",\"text\":\""
                + text + "\"}],\"usage\":{\"input_tokens\":" + input
                + ",\"cache_read_input_tokens\":" + cacheRead
                + ",\"output_tokens\":" + output + "}}}";
    }

    @Test
    @DisplayName("认不出的 JSON 行（例如 system/thinking_tokens 心跳）直接丢掉")
    void ignoresUnknownSystemEvents() {
        parser.line("""
                {"type":"system","subtype":"thinking_tokens","estimated_tokens":42}""", recorder);
        assertThat(recorder.thoughts).isEmpty();
        assertThat(recorder.texts).isEmpty();
        assertThat(recorder.tools).isEmpty();
    }

    @Test
    @DisplayName("不是 JSON 的行 → 原文当正文推给前端（任何 harness 都能有输出）")
    void rawLinesBecomeText() {
        parser.line("Reading index.html", recorder);
        parser.line("  ", recorder);
        assertThat(recorder.texts).containsExactly("Reading index.html\n");
    }

    @Test
    @DisplayName("工具名映射：读 / 写 / 执行 / 其它")
    void mapsToolKinds() {
        parser.line(toolUse("Read", "\"file_path\":\"a/b/style.css\""), recorder);
        parser.line(toolUse("Bash", "\"command\":\"npm run build\""), recorder);
        parser.line(toolUse("WebFetch", ""), recorder);

        assertThat(recorder.tools.get(0)).startsWith("read|").endsWith("style.css");
        assertThat(recorder.tools.get(1)).startsWith("run|").endsWith("npm run build");
        assertThat(recorder.tools.get(2)).startsWith("check|");
    }

    private static String toolUse(String name, String input) {
        String body = input.isBlank() ? "{}" : "{" + input + "}";
        return "{\"type\":\"assistant\",\"message\":{\"content\":[{\"type\":\"tool_use\",\"name\":\""
                + name + "\",\"input\":" + body + "}]}}";
    }

    private static final class Recorder implements HarnessOutputParser.Listener {
        private final List<String> thoughts = new ArrayList<>();
        private final List<String> texts = new ArrayList<>();
        private final List<String> tools = new ArrayList<>();
        /** 所有 usage 回调（逐轮 + 整轮兜底），按到达顺序 */
        private final List<Integer> usage = new ArrayList<>();
        /** 走"整轮累计"通道的那些（result 行） */
        private final List<Integer> runTotals = new ArrayList<>();

        @Override
        public void thinking(String text) {
            thoughts.add(text);
        }

        @Override
        public void text(String text) {
            texts.add(text);
        }

        @Override
        public void tool(String kind, String title, String detail) {
            tools.add(kind + "|" + title + "|" + detail);
        }

        @Override
        public void usage(int totalTokens) {
            usage.add(totalTokens);
        }

        @Override
        public void runUsage(int totalTokens) {
            runTotals.add(totalTokens);
            usage(totalTokens);
        }
    }
}
