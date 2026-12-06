package com.loom.agent.adapter;

import com.loom.agent.AgentTestApplication;
import com.loom.agent.client.ModelClient;
import com.loom.agent.client.ModelClientFactory;
import com.loom.agent.client.ModelProperties;
import com.loom.agent.model.AgentDef;
import com.loom.agent.model.ChatMessage;
import com.loom.agent.model.ModelDef;
import com.loom.agent.model.ToolEvent;
import com.loom.agent.service.CatalogService;
import com.loom.agent.service.KeyRouter;
import com.loom.common.settings.SettingsService;
import com.loom.user.crypto.KeyCipher;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.transaction.annotation.Transactional;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 自研 loop 的<b>工具循环</b>：真的执行工具、真的把结果回灌、真的再去问一次模型。
 *
 * <p>模型客户端是本地的"剧本" stub（按顺序回放回复），不需要网络。
 * 这里要钉住的是四件容易做漏、做错了又很难发现的事：
 * <ol>
 *   <li><b>工具被真的执行了</b>（文件真的出现在 {@code public/} 里，而不只是"回了条消息"）；</li>
 *   <li><b>结果被回灌了</b>（下一次请求的消息列表里能看到 assistant 的 tool_calls 与
 *       role=tool 的结果，内容就是文件内容）；</li>
 *   <li><b>第二轮真的发起了</b>；</li>
 *   <li><b>轮数上限与取消</b>：一直要工具时会停在 24 轮且不报错；中途取消要抛
 *       {@link RunCancelledException}，而不是被包成"运行失败"。</li>
 * </ol>
 *
 * <p>另外两条是回归：模型不返回 tool_calls 时必须还能走老的 {@code <<<FILE>>>} 文件块协议；
 * 提示词必须是"文件清单优先"（历史 ≤3 条、清单里有字节数与开头内容）。
 */
@SpringBootTest(classes = AgentTestApplication.class)
@Transactional
class LlmAgentAdapterToolLoopTest {

    @TempDir
    Path dataDir;

    @Autowired
    private KeyCipher cipher;

    @Autowired
    private CatalogService catalog;

    /** 可调业务参数（输出上限、超时、站点上限）来自真实设置表 */
    @Autowired
    private SettingsService settings;

    private Path publicDir;
    private ModelDef model;
    private AgentDef agent;

    @BeforeEach
    void setUp() throws Exception {
        publicDir = dataDir.resolve("workspaces/site_1/public");
        Files.createDirectories(publicDir);

        model = new ModelDef();
        model.setId("deepseek-flash");
        model.setName("DeepSeek Flash");
        model.setProvider("DEEPSEEK");
        model.setProtocols(new ArrayList<>(List.of("OPENAI", "ANTHROPIC")));
        model.setBaseUrl("https://api.deepseek.com");
        model.setApiKeyCipher(cipher.encrypt("sk-tool-loop-test"));

        agent = new AgentDef();
        agent.setId("api-direct");
        agent.setName("自研 Loop");
        agent.setKind(AgentDef.KIND_LLM);
        agent.setProtocols(new ArrayList<>(List.of("OPENAI", "ANTHROPIC")));
    }

    /** 按顺序回放回复的假客户端：记下每一次请求，回复不够就重复最后一条 */
    private static final class ScriptedClient implements ModelClient {

        private final List<ChatReply> replies;
        private final List<ChatRequest> requests = new ArrayList<>();

        ScriptedClient(List<ChatReply> replies) {
            this.replies = replies;
        }

        @Override
        public Protocol protocol() {
            return Protocol.OPENAI;
        }

        @Override
        public ChatReply chat(ChatRequest request, String apiKey, StreamListener listener) {
            requests.add(request);
            return replies.get(Math.min(requests.size() - 1, replies.size() - 1));
        }
    }

    private LlmAgentAdapter adapterFor(ScriptedClient client) {
        return new LlmAgentAdapter(new ModelClientFactory(List.of(client)), new KeyRouter(cipher),
                new ModelProperties(java.util.Map.of()), settings, catalog);
    }

    private RunContext context(String userContent, List<ChatMessage> history,
                               java.util.function.BooleanSupplier cancelled) {
        return new RunContext("u_1", "site_1", "我的站点", "个人作品", publicDir, agent, model, "",
                history, userContent, 0, cancelled);
    }

    private RunContext context(String userContent) {
        return context(userContent, List.of(), () -> false);
    }

    /** 收事件的 sink：工具卡片、正文、用量都留下来 */
    private static final class Sink implements EventSink {
        final List<String> statuses = new ArrayList<>();
        final List<ToolEvent> tools = new ArrayList<>();
        final List<String> deltas = new ArrayList<>();
        final List<String> thoughts = new ArrayList<>();
        final List<Integer> usages = new ArrayList<>();

        @Override
        public void status(String message) {
            statuses.add(message);
        }

        @Override
        public void tool(ToolEvent event) {
            tools.add(event);
        }

        @Override
        public void delta(String text) {
            deltas.add(text);
        }

        @Override
        public void thinking(String text) {
            thoughts.add(text);
        }

        @Override
        public void usage(int totalTokens) {
            usages.add(totalTokens);
        }

        String text() {
            return String.join("", deltas);
        }
    }

    private static ModelClient.ChatReply toolReply(String text, int in, int out,
                                                   ModelClient.ToolCall... calls) {
        return new ModelClient.ChatReply(text, in, out, "tool_calls", 0, List.of(calls));
    }

    // ------------------------------------------------------------ 工具循环

    @Test
    @DisplayName("★ 一轮要工具 → 真执行 → 结果回灌 → 再调一次 → 模型收尾，文件真的被写出来")
    void runsToolLoopAndFeedsResultsBack() throws Exception {
        Files.writeString(publicDir.resolve("index.html"), "<html>旧版本，没有页脚</html>");
        ScriptedClient client = new ScriptedClient(List.of(
                // 第 1 轮：先读现有页面（模型该做的事）
                toolReply("我先看一下现有页面。", 100, 20,
                        new ModelClient.ToolCall("call_read", "read_file",
                                "{\"path\":\"index.html\"}")),
                // 第 2 轮：按读到的内容改写
                toolReply("", 200, 40,
                        new ModelClient.ToolCall("call_write", "write_file",
                                "{\"path\":\"index.html\","
                                        + "\"content\":\"<html>旧版本，没有页脚<footer>© 2026</footer></html>\"}")),
                // 第 3 轮：不再要工具，给一句总结
                new ModelClient.ChatReply("页脚已经加上 © 2026。", 300, 30, "stop", 0)));

        Sink sink = new Sink();
        adapterFor(client).run(context("在现有站点上加一个页脚，写 © 2026"), sink);

        // 1) 工具被真的执行了：产物文件真的改了
        assertThat(publicDir.resolve("index.html")).exists();
        assertThat(Files.readString(publicDir.resolve("index.html")))
                .contains("<footer>© 2026</footer>");

        // 2) 结果被回灌了：第 2 次请求里能看到 assistant 的 tool_calls + role=tool 的结果
        assertThat(client.requests).as("工具循环要真的再去问一次模型").hasSize(3);
        List<ModelClient.Message> second = client.requests.get(1).messages();
        assertThat(second).hasSize(3);
        assertThat(second.get(1).hasToolCalls()).isTrue();
        assertThat(second.get(1).toolCalls().get(0).name()).isEqualTo("read_file");
        assertThat(second.get(1).toolCalls().get(0).id()).isEqualTo("call_read");
        assertThat(second.get(2).role()).isEqualTo("tool");
        assertThat(second.get(2).toolCallId()).isEqualTo("call_read");
        assertThat(second.get(2).content())
                .as("回灌的内容就是工具真实返回的文件内容")
                .contains("旧版本，没有页脚");

        // 第 3 次请求带着第 2 轮的写入结果
        List<ModelClient.Message> third = client.requests.get(2).messages();
        assertThat(third).hasSize(5);
        assertThat(third.get(4).role()).isEqualTo("tool");
        assertThat(third.get(4).content()).contains("已写入 index.html");

        // 3) 请求里带了工具定义（没有工具，模型不可能要工具）
        assertThat(client.requests.get(0).tools()).extracting(ModelClient.ToolSpec::name)
                .containsExactly("list_files", "read_file", "write_file");
        // 而且三个工具里没有命令执行
        assertThat(client.requests.get(0).tools()).extracting(ModelClient.ToolSpec::name)
                .noneMatch(name -> name.contains("bash") || name.contains("run"));

        // 4) 界面上看得见：read → write → check，detail 里有路径与字节数
        assertThat(sink.tools).extracting(ToolEvent::kind)
                .containsExactly("read", "read", "write", "check");
        assertThat(sink.tools.get(1).title()).isEqualTo("读取文件");
        assertThat(sink.tools.get(1).detail()).contains("index.html").contains("字节");
        assertThat(sink.tools.get(2).title()).isEqualTo("写入文件");
        assertThat(sink.tools.get(2).detail()).contains("index.html").contains("字节");
        assertThat(sink.tools.get(2).status()).isEqualTo("done");

        // 5) 每一轮都报一次 usage（"这一次调用"的语义）
        assertThat(sink.usages).containsExactly(120, 240, 330);
        // 6) 中间轮次的话 + 最后的总结都推给用户了
        assertThat(sink.text()).contains("我先看一下现有页面").contains("© 2026");
    }

    @Test
    @DisplayName("★ 触到 24 轮上限：停下但<b>不报错</b>，已经写下的文件保留，对话里注明原因")
    void stopsAtRoundLimitWithoutFailing() throws Exception {
        // 第 1 轮写一个文件，之后一直要 list_files（不写盘，模拟"陷入反复看清单"的坏循环）
        List<ModelClient.ChatReply> script = new ArrayList<>();
        script.add(toolReply("", 10, 10,
                new ModelClient.ToolCall("c0", "write_file",
                        "{\"path\":\"index.html\",\"content\":\"<html>ok</html>\"}")));
        for (int i = 1; i < LlmAgentAdapter.MAX_ROUNDS; i++) {
            script.add(toolReply("", 10, 10,
                    new ModelClient.ToolCall("c" + i, "list_files", "{}")));
        }
        ScriptedClient client = new ScriptedClient(script);

        Sink sink = new Sink();
        adapterFor(client).run(context("一直看清单"), sink);

        assertThat(client.requests)
                .as("停在 24 轮，不多打一次")
                .hasSize(LlmAgentAdapter.MAX_ROUNDS);
        assertThat(LlmAgentAdapter.MAX_ROUNDS).isEqualTo(24);
        assertThat(publicDir.resolve("index.html")).exists();
        assertThat(sink.text())
                .as("要告诉用户为什么停了")
                .contains("24 轮")
                .contains("先停在这里");
        assertThat(sink.statuses).anyMatch(status -> status.contains("24 轮上限"));
        assertThat(sink.usages).hasSize(LlmAgentAdapter.MAX_ROUNDS);
    }

    @Test
    @DisplayName("★ 循环中途取消：抛 RunCancelledException（用户点的是停止，不是运行失败）")
    void cancelMidLoopThrowsRunCancelled() {
        // 每轮都只要工具，永远不会自己停 —— 只能靠取消
        ScriptedClient client = new ScriptedClient(List.of(
                toolReply("", 10, 10,
                        new ModelClient.ToolCall("c1", "list_files", "{}"))));
        // 第 1 轮打完（requests 里已经有一条）就置取消标志：第 2 轮开头必须抛
        RunContext cancelling = context("改一下", List.of(), () -> !client.requests.isEmpty());

        assertThatThrownBy(() -> adapterFor(client).run(cancelling, new Sink()))
                .isInstanceOf(RunCancelledException.class);
        assertThat(client.requests).as("取消之后不能再打第二次模型").hasSize(1);
    }

    @Test
    @DisplayName("工具调用超出一轮上限：多出来的也回一条错误结果（协议要求每个 id 都有结果）")
    void capsToolCallsPerRoundButStillAnswersEveryCall() throws Exception {
        List<ModelClient.ToolCall> calls = new ArrayList<>();
        // 第一条真的写一个文件（否则"一个文件都没写"本身就该报错），其余都是只看不动
        calls.add(new ModelClient.ToolCall("c0", "write_file",
                "{\"path\":\"index.html\",\"content\":\"<html>ok</html>\"}"));
        for (int i = 1; i < 10; i++) {
            calls.add(new ModelClient.ToolCall("c" + i, "list_files", "{}"));
        }
        ScriptedClient client = new ScriptedClient(List.of(
                new ModelClient.ChatReply("", 10, 10, "tool_calls", 0, calls),
                new ModelClient.ChatReply("看完了。", 10, 10, "stop", 0)));

        Sink sink = new Sink();
        adapterFor(client).run(context("改一下"), sink);

        List<ModelClient.Message> second = client.requests.get(1).messages();
        // user + assistant + 10 条 tool 结果
        assertThat(second).hasSize(12);
        assertThat(second.subList(2, 12)).allMatch(message -> "tool".equals(message.role()));
        assertThat(second.get(11).content()).contains("最多执行");
        assertThat(publicDir.resolve("index.html")).exists();
        assertThat(sink.tools).extracting(ToolEvent::kind)
                .as("界面只推前 8 张卡片（+ 收尾的检查），工具仍然按协议回结果")
                .containsExactly("read", "write", "read", "read", "read", "read", "read", "read",
                        "read", "check");
    }

    @Test
    @DisplayName("模型只要工具但一次都没写文件：明确失败（站点没有任何变化）")
    void failsWhenNothingWasWritten() {
        ScriptedClient client = new ScriptedClient(List.of(
                toolReply("", 10, 10, new ModelClient.ToolCall("c1", "read_file",
                        "{\"path\":\"index.html\"}")),
                new ModelClient.ChatReply("看完了，没什么要改的。", 10, 10, "stop", 0)));

        assertThatThrownBy(() -> adapterFor(client).run(context("看看"), new Sink()))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("没有写入任何文件");
    }

    // ------------------------------------------------------------ 旧协议兜底（回归）

    @Test
    @DisplayName("★ 无 tool_calls 但有正文：仍走 <<<FILE>>> 文件块协议（回归，不因为有了循环就丢掉）")
    void fallsBackToFileBlocksWhenNoToolCalls() throws Exception {
        ScriptedClient client = new ScriptedClient(List.of(new ModelClient.ChatReply("""
                页脚加好了。

                <<<FILE index.html>>>
                <html><footer>© 2026</footer></html>
                <<<END>>>
                """, 100, 200, "stop", 0)));

        Sink sink = new Sink();
        adapterFor(client).run(context("加个页脚"), sink);

        assertThat(client.requests).as("有文件块就不该重试").hasSize(1);
        assertThat(Files.readString(publicDir.resolve("index.html")))
                .contains("<footer>© 2026</footer>");
        assertThat(sink.text()).contains("页脚加好了").doesNotContain("<<<FILE");
        assertThat(sink.tools).extracting(ToolEvent::kind)
                .containsExactly("read", "write", "check");
    }

    @Test
    @DisplayName("★ 零工具调用 + 零文件块：仍然重试一次（简短模式），与旧行为一致")
    void stillRetriesOnceWhenNothingAtAll() {
        ScriptedClient client = new ScriptedClient(List.of(
                new ModelClient.ChatReply("好的，我先想想整体氛围。", 100, 60, "stop", 0)));

        assertThatThrownBy(() -> adapterFor(client).run(context("做一个页面"), new Sink()))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("两次尝试都没有产出文件块");

        assertThat(client.requests).hasSize(2);
        assertThat(client.requests.get(1).reasoningEffort()).isEqualTo("minimal");
        assertThat(client.requests.get(1).messages().get(0).content()).contains("【重试】");
        // 重试那次不再带工具：它既然不认工具，就让它一次把文件块写全
        assertThat(client.requests.get(1).tools()).isEmpty();
    }

    // ------------------------------------------------------------ 提示词（A 方案）

    @Test
    @DisplayName("★ 提示词：历史只带最近 3 条，文件清单含字节数与开头内容")
    void promptCarriesFileListingAndFewHistory() throws Exception {
        Files.writeString(publicDir.resolve("index.html"),
                "<!DOCTYPE html>\n<html>\n<head><title>花房</title></head>\n<body>花房 v1</body>\n</html>");
        Files.writeString(publicDir.resolve("styles.css"), "body { margin: 0; }");

        List<ChatMessage> history = new ArrayList<>();
        for (int i = 1; i <= 6; i++) {
            history.add(message(i % 2 == 1 ? ChatMessage.ROLE_USER : ChatMessage.ROLE_ASSISTANT,
                    "第" + i + "条历史内容"));
        }

        ScriptedClient client = new ScriptedClient(List.of(new ModelClient.ChatReply(
                "<<<FILE index.html>>>\n<html>新</html>\n<<<END>>>", 10, 10, "stop", 0)));
        adapterFor(client).run(context("换成低饱和花房", history, () -> false), new Sink());

        String prompt = client.requests.get(0).messages().get(0).content();
        // 文件清单优先：路径 + 字节数 + 开头内容
        assertThat(prompt).contains("- index.html · ");
        assertThat(prompt).contains("字节");
        assertThat(prompt).contains("花房 v1");
        assertThat(prompt).contains("- styles.css · ");
        assertThat(prompt).contains("body { margin: 0; }");
        // 历史砍到最近 3 条：第 1-3 条不能出现
        assertThat(prompt).contains("只带最近 3 条");
        assertThat(prompt).contains("第4条").contains("第5条").contains("第6条");
        assertThat(prompt).doesNotContain("第1条历史内容")
                .doesNotContain("第2条历史内容")
                .doesNotContain("第3条历史内容");
        // 提示词里要明确告诉模型有哪三个工具、改文件必须用 write_file
        String system = client.requests.get(0).system();
        assertThat(system).contains("list_files").contains("read_file").contains("write_file")
                .contains("改文件必须用 write_file");
    }

    @Test
    @DisplayName("★ 上下文超过窗口 60%：历史降到 1 条、文件只留清单（不再给内容摘要）")
    void promptSwitchesToAggressiveTrimUnderContextPressure() throws Exception {
        Files.writeString(publicDir.resolve("index.html"), "<html>花房 v1</html>");
        model.setContextWindow(1000);

        List<ChatMessage> history = List.of(
                message(ChatMessage.ROLE_USER, "第一条"),
                message(ChatMessage.ROLE_ASSISTANT, "第二条"),
                message(ChatMessage.ROLE_USER, "第三条"));

        ScriptedClient client = new ScriptedClient(List.of(new ModelClient.ChatReply(
                "<<<FILE index.html>>>\n<html>新</html>\n<<<END>>>", 10, 10, "stop", 0)));
        // contextUsed = 700 → 700 >= 1000 * 0.6
        RunContext pressed = new RunContext("u_1", "site_1", "我的站点", "个人作品", publicDir,
                agent, model, "", history, "再改一版", 700, () -> false);
        adapterFor(client).run(pressed, new Sink());

        String prompt = client.requests.get(0).messages().get(0).content();
        assertThat(prompt).contains("只列清单").contains("700 tokens");
        assertThat(prompt).contains("- index.html · ");
        assertThat(prompt).as("激进档不再给文件内容摘要").doesNotContain("花房 v1");
        assertThat(prompt).contains("只带最近 1 条").contains("第三条");
        assertThat(prompt).doesNotContain("第一条").doesNotContain("第二条");
    }

    @Test
    @DisplayName("窗口没填（老数据）时不做激进裁剪：编不出比例就不猜")
    void promptModeFallsBackToNormalWhenWindowMissing() {
        model.setContextWindow(null);
        RunContext context = new RunContext("u_1", "site_1", "站", "分类", publicDir, agent, model,
                "", List.of(), "x", 999_999, () -> false);

        LlmAgentAdapter.PromptMode mode = LlmAgentAdapter.PromptMode.of(context);

        assertThat(mode.tight()).isFalse();
        assertThat(mode.maxHistory()).isEqualTo(LlmAgentAdapter.MAX_HISTORY);
        assertThat(mode.fileHeadChars()).isEqualTo(LlmAgentAdapter.FILE_HEAD_CHARS);
        assertThat(LlmAgentAdapter.MAX_HISTORY).isEqualTo(3);
    }

    private static ChatMessage message(String role, String content) {
        ChatMessage message = new ChatMessage();
        message.setRole(role);
        message.setContent(content);
        return message;
    }
}
