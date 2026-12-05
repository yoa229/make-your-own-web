package com.loom.agent.adapter;

import com.loom.agent.AgentTestApplication;
import com.loom.agent.client.ModelClient;
import com.loom.agent.client.ModelClientFactory;
import com.loom.agent.client.ModelProperties;
import com.loom.agent.model.AgentDef;
import com.loom.agent.model.ModelDef;
import com.loom.agent.model.ToolEvent;
import com.loom.agent.service.CatalogService;
import com.loom.agent.service.KeyRouter;
import com.loom.common.api.BizException;
import com.loom.common.api.ErrorCode;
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
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 适配器的集成测试。
 *
 * <p>模型客户端是本地 stub，不需要网络；但 {@link KeyRouter} 要真的能解（或解不出）
 * <b>模型自带的 Key</b>，所以 {@link KeyCipher} 与 {@link CatalogService} 都从 Spring 上下文里拿，
 * 打的是真实 MySQL（{@code loom_test}）。本类不写库，{@code @Transactional} 只是为了
 * 让目录种子落在事务里（结束回滚，不在测试库里留数据）。
 */
@SpringBootTest(classes = AgentTestApplication.class)
@Transactional
class LlmAgentAdapterTest {

    private static final String REPLY = """
            我把首屏换成了低饱和的花房，留白更多了一些。

            <<<FILE index.html>>>
            <html><body>花房 v1</body></html>
            <<<END>>>

            <<<FILE styles.css>>>
            body { margin: 0; }
            <<<END>>>
            """;

    private static final String PLAINTEXT_KEY = "sk-model-owned-key-9876";

    /** 模型先想到的东西：只该出现在 SSE 的 thinking 事件里，绝不该落盘 */
    private static final String THINKING = "先把首屏做成大留白，再配低饱和的花房色。";

    @TempDir
    Path dataDir;

    @Autowired
    private KeyCipher cipher;

    @Autowired
    private CatalogService catalog;

    /** 可调业务参数（输出上限、超时）来自真实设置表 */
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

        agent = new AgentDef();
        agent.setId("dsh");
        agent.setName("DSH");
        agent.setProtocols(new ArrayList<>(List.of("OPENAI")));
    }

    /** 给模型配一把 Key（走真实的 AES-GCM 加密，和线上同一套） */
    private void withKey() {
        model.setApiKeyCipher(cipher.encrypt(PLAINTEXT_KEY));
    }

    private LlmAgentAdapter adapter(String reply) {
        return adapter(reply, new AtomicReference<>());
    }

    private LlmAgentAdapter adapter(String reply, AtomicReference<String> seenBaseUrl) {
        return adapter(reply, seenBaseUrl, new AtomicReference<>());
    }

    private LlmAgentAdapter adapter(
            String reply, AtomicReference<String> seenBaseUrl, AtomicReference<String> seenModelId
    ) {
        KeyRouter router = new KeyRouter(cipher);

        ModelClient stub = new ModelClient() {
            @Override
            public Protocol protocol() {
                return Protocol.OPENAI;
            }

            @Override
            public ChatReply chat(ChatRequest request, String apiKey, StreamListener listener) {
                seenBaseUrl.set(request.baseUrl());
                // 请求体里的 model —— 必须是上游模型名，不能是站内标识
                seenModelId.set(request.modelId());
                // 真实的推理型模型会先吐思考内容：它只能进 sink（展示），不能进文件
                listener.thinking(THINKING);
                listener.text("（模型侧的正文增量不往前端推）");
                return new ChatReply(reply, 120, 40);
            }
        };
        return new LlmAgentAdapter(new ModelClientFactory(List.of(stub)), router,
                new ModelProperties(java.util.Map.of()), settings, catalog);
    }

    private RunContext context(String userContent) {
        return new RunContext("u_1", "site_1", "我的站点", "个人作品", publicDir, agent, model, "",
                List.of(), userContent, () -> false);
    }

    private static final class Sink implements EventSink {
        final List<String> statuses = new ArrayList<>();
        final List<ToolEvent> tools = new ArrayList<>();
        final List<String> deltas = new ArrayList<>();
        final List<String> thoughts = new ArrayList<>();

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
    }

    // ------------------------------------------------------------ 正常路径

    @Test
    @DisplayName("解析模型返回的文件块并真正写盘")
    void writesFilesFromModelReply() throws Exception {
        withKey();
        LlmAgentAdapter adapter = adapter(REPLY);
        Sink sink = new Sink();

        adapter.run(context("把首屏换成花房"), sink);

        assertThat(publicDir.resolve("index.html")).exists();
        assertThat(Files.readString(publicDir.resolve("index.html"))).contains("花房 v1");
        assertThat(publicDir.resolve("styles.css")).exists();
        assertThat(Files.readString(publicDir.resolve("styles.css"))).contains("margin: 0");
    }

    @Test
    @DisplayName("☆ 思考内容只往前端推，绝不写进站点文件")
    void thinkingIsForwardedButNeverWrittenToDisk() throws Exception {
        withKey();
        LlmAgentAdapter adapter = adapter(REPLY);
        Sink sink = new Sink();

        adapter.run(context("把首屏换成花房"), sink);

        assertThat(sink.thoughts)
                .as("思考内容要实时交给 SSE，用户看得见")
                .containsExactly(THINKING);
        for (Path file : List.of(publicDir.resolve("index.html"), publicDir.resolve("styles.css"))) {
            assertThat(Files.readString(file))
                    .as("思考内容不是站点代码，落盘就是垃圾：%s", file.getFileName())
                    .doesNotContain(THINKING);
        }
        assertThat(String.join("", sink.deltas))
                .as("思考内容也不能混进给用户的正文")
                .doesNotContain(THINKING);
    }

    @Test
    @DisplayName("工具卡片：读 → 每个文件一次写 → 检查")
    void emitsToolEvents() throws Exception {
        withKey();
        LlmAgentAdapter adapter = adapter(REPLY);
        Sink sink = new Sink();

        adapter.run(context("改一下"), sink);

        assertThat(sink.statuses).isNotEmpty();
        assertThat(sink.tools).extracting(ToolEvent::kind)
                .containsExactly("read", "write", "write", "check");
    }

    @Test
    @DisplayName("给用户的说明文字里不包含文件块标记")
    void replyTextExcludesFileBlocks() throws Exception {
        withKey();
        LlmAgentAdapter adapter = adapter(REPLY);
        Sink sink = new Sink();

        adapter.run(context("改一下"), sink);

        String deltas = String.join("", sink.deltas);
        assertThat(deltas).contains("花房");
        assertThat(deltas).doesNotContain("<<<FILE");
        assertThat(deltas).doesNotContain("margin: 0");
    }

    @Test
    @DisplayName("会把当前站点已有文件带进提示词（让模型看到现状）")
    void readsExistingFilesIntoPrompt() throws Exception {
        Files.writeString(publicDir.resolve("index.html"), "<html>旧版本</html>");
        List<String> seenPrompts = new ArrayList<>();
        withKey();

        ModelClient stub = new ModelClient() {
            @Override
            public Protocol protocol() {
                return Protocol.OPENAI;
            }

            @Override
            public ChatReply chat(ChatRequest request, String apiKey, StreamListener listener) {
                request.messages().forEach(m -> seenPrompts.add(m.content()));
                return new ChatReply(REPLY, 1, 1);
            }
        };
        new LlmAgentAdapter(new ModelClientFactory(List.of(stub)), new KeyRouter(cipher),
                new ModelProperties(java.util.Map.of()), settings, catalog)
                .run(context("继续改"), new Sink());

        assertThat(String.join("\n", seenPrompts))
                .contains("旧版本")
                .contains("继续改");
    }

    // ------------------------------------------------------------ 安全

    @Test
    @DisplayName("模型想写 ../ 越界路径时被拒绝，不会写到站点目录之外")
    void rejectsPathTraversal() throws Exception {
        String evil = """
                <<<FILE ../../evil.html>>>
                pwned
                <<<END>>>
                """;
        withKey();
        LlmAgentAdapter adapter = adapter(evil);

        assertThatThrownBy(() -> adapter.run(context("x"), new Sink()))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("没有成功写入任何文件");

        assertThat(dataDir.resolve("workspaces/site_1/evil.html")).doesNotExist();
        assertThat(dataDir.resolve("evil.html")).doesNotExist();
    }

    @Test
    @DisplayName("非法后缀（如 .sh）不会被写入")
    void rejectsDisallowedExtension() throws Exception {
        String evil = """
                <<<FILE deploy.sh>>>
                rm -rf /
                <<<END>>>
                <<<FILE index.html>>>
                <html>ok</html>
                <<<END>>>
                """;
        withKey();
        LlmAgentAdapter adapter = adapter(evil);
        Sink sink = new Sink();

        adapter.run(context("x"), sink);

        assertThat(publicDir.resolve("deploy.sh")).doesNotExist();
        assertThat(publicDir.resolve("index.html")).exists();
        assertThat(sink.tools).extracting(ToolEvent::kind).containsExactly("read", "write", "check");
    }

    // ------------------------------------------------------------ Key 跟着模型走

    @Test
    @DisplayName("★ 平台模型没有 Key：available=false，跑一轮报 60001 且不写任何文件")
    void requiresApiKey() throws Exception {
        LlmAgentAdapter adapter = adapter(REPLY);

        assertThat(adapter.available("u_1", model)).isFalse();
        assertThatThrownBy(() -> adapter.run(context("x"), new Sink()))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("DeepSeek Flash")
                // 平台模型没 Key 时，用户改不了：文案必须指向管理员 / 部署环境变量
                .hasMessageContaining("平台模型")
                .hasMessageContaining("管理台")
                .hasMessageContaining("LOOM_PLATFORM_API_KEY")
                .extracting(e -> ((BizException) e).errorCode())
                .isEqualTo(ErrorCode.KEY_NOT_CONFIGURED);

        // 关键：报错发生在任何写盘动作之前
        assertThat(Files.list(publicDir).toList()).isEmpty();
    }

    @Test
    @DisplayName("★ 自建模型没有 Key：报错指向设置页（那是用户自己能改的地方）")
    void requiresApiKeyForOwnModel() {
        model.setCategory(ModelDef.CATEGORY_USER);
        model.setOwnerId("u_1");
        LlmAgentAdapter adapter = adapter(REPLY);

        assertThatThrownBy(() -> adapter.run(context("x"), new Sink()))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("DeepSeek Flash")
                .hasMessageContaining("设置页")
                .extracting(e -> ((BizException) e).errorCode())
                .isEqualTo(ErrorCode.KEY_NOT_CONFIGURED);
    }

    @Test
    @DisplayName("★ 模型自带 Key 就能跑（Key 不再按供应商去别处查）")
    void availableWhenModelHasOwnKey() throws Exception {
        withKey();
        LlmAgentAdapter adapter = adapter(REPLY);

        assertThat(adapter.available("u_1", model)).isTrue();
    }

    @Test
    @DisplayName("模型自带的 base_url 会原样传给客户端（不再按 provider 猜地址）")
    void passesModelBaseUrlToClient() {
        withKey();
        model.setBaseUrl("https://my-own-gateway.example.com/v1");
        AtomicReference<String> seenBaseUrl = new AtomicReference<>();

        adapter(REPLY, seenBaseUrl).run(context("x"), new Sink());

        assertThat(seenBaseUrl.get()).isEqualTo("https://my-own-gateway.example.com/v1");
    }

    @Test
    @DisplayName("模型没填 base_url 时按 provider 兜底")
    void fallsBackToProviderBaseUrl() {
        withKey();
        model.setBaseUrl(null);
        AtomicReference<String> seenBaseUrl = new AtomicReference<>();

        adapter(REPLY, seenBaseUrl).run(context("x"), new Sink());

        assertThat(seenBaseUrl.get()).isEqualTo("https://api.deepseek.com");
    }

    // ------------------------------------------------------------ 上游模型名

    @Test
    @DisplayName("★ 请求体里的 model 用「上游模型名」，不是站内标识（缺陷 1 的验收点）")
    void sendsUpstreamModelNameInsteadOfId() {
        withKey();
        // 站内标识是用户建模型时按显示名自动生成的（「我的 DeepSeek」→ my-deepseek）
        model.setId("my-deepseek");
        model.setName("我的 DeepSeek");
        // 上游模型名才是厂商认得的那个
        model.setUpstreamModel("deepseek-chat");

        AtomicReference<String> seenModelId = new AtomicReference<>();
        adapter(REPLY, new AtomicReference<>(), seenModelId).run(context("x"), new Sink());

        assertThat(seenModelId.get())
                .as("发上游的必须是 deepseek-chat；发 my-deepseek 会被厂商 400")
                .isEqualTo("deepseek-chat")
                .isNotEqualTo("my-deepseek");
    }

    @Test
    @DisplayName("上游模型名为空时回退到 id（老数据的兼容路径）")
    void fallsBackToIdWhenUpstreamModelMissing() {
        withKey();
        model.setId("deepseek-flash");
        model.setUpstreamModel(null);

        AtomicReference<String> seenModelId = new AtomicReference<>();
        adapter(REPLY, new AtomicReference<>(), seenModelId).run(context("x"), new Sink());

        assertThat(seenModelId.get()).isEqualTo("deepseek-flash");
    }

    // ------------------------------------------------------------ 纯解析

    @Test
    @DisplayName("文件块解析：支持多个文件，容忍块前后的空行")
    void parseFiles() {
        List<LlmAgentAdapter.SiteFile> files = LlmAgentAdapter.parseFiles(REPLY);

        assertThat(files).hasSize(2);
        assertThat(files.get(0).name()).isEqualTo("index.html");
        assertThat(files.get(0).content()).startsWith("<html>");
        assertThat(files.get(1).name()).isEqualTo("styles.css");
    }

    @Test
    @DisplayName("模型没按格式返回时解析为空，不会误写文件")
    void parseFilesEmptyWhenModelIgnoresFormat() {
        assertThat(LlmAgentAdapter.parseFiles("这是纯文本，没有文件块")).isEmpty();
    }

    @Test
    @DisplayName("输出被 max_tokens 截断时：完整文件照常落盘，半截文件被丢弃并提示")
    void handlesTruncatedOutput() throws Exception {
        String truncated = """
                文件太长被截断了。

                <<<FILE styles.css>>>
                body { margin: 0; }
                <<<END>>>

                <<<FILE index.html>>>
                <html><body>写到这里就断了
                """;
        LlmAgentAdapter.ParseResult parsed = LlmAgentAdapter.parse(truncated);

        assertThat(parsed.files()).hasSize(1);
        assertThat(parsed.files().get(0).name()).isEqualTo("styles.css");
        assertThat(parsed.dropped()).containsExactly("index.html");

        withKey();
        LlmAgentAdapter adapter = adapter(truncated);
        Sink sink = new Sink();
        adapter.run(context("生成整站"), sink);

        // 完整的那个文件写进去了，半截的没有
        assertThat(publicDir.resolve("styles.css")).exists();
        assertThat(publicDir.resolve("index.html")).doesNotExist();
        // 并且明确告知用户发生了什么
        assertThat(String.join("", sink.deltas)).contains("截断").contains("index.html");
    }

    @Test
    @DisplayName("全部被截断、一个完整块都没有时直接失败，不写任何文件")
    void failsWhenOnlyTruncatedBlocks() throws Exception {
        String truncated = "<<<FILE index.html>>>\n<html>半截\n";
        withKey();
        LlmAgentAdapter adapter = adapter(truncated);

        assertThatThrownBy(() -> adapter.run(context("x"), new Sink()))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("截断");

        assertThat(publicDir.resolve("index.html")).doesNotExist();
    }

    @Test
    @DisplayName("模型只返回文件块没有说明文字时，自动补一句给用户的回复")
    void replyTextFallback() {
        List<LlmAgentAdapter.SiteFile> files = LlmAgentAdapter.parseFiles(REPLY);
        String text = LlmAgentAdapter.replyText(
                "<<<FILE index.html>>>\n<html/>\n<<<END>>>", files);

        assertThat(text).contains("改好了").contains("index.html");
    }
}
