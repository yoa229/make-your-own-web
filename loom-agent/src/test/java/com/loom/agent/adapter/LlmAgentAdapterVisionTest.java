package com.loom.agent.adapter;

import com.loom.agent.AgentTestApplication;
import com.loom.agent.client.ModelClient;
import com.loom.agent.client.ModelClientFactory;
import com.loom.agent.client.ModelProperties;
import com.loom.agent.model.AgentDef;
import com.loom.agent.model.AttachmentFile;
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
import java.util.Base64;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 自研 Loop（{@code api-direct}）怎么把图片送进模型请求。
 *
 * <p>三件事必须成立，缺一条用户就会看到"胡说八道的回复"而不是报错：
 * <ol>
 *   <li>图片挂在<b>那一条用户消息</b>上（提示词 + 图在同一条里），
 *       mime 来自判定结果、base64 是文件真实内容；</li>
 *   <li>工具循环的后续轮次<b>仍然看得见图</b> —— 那条消息一直留在 messages 里，
 *       不是只在第 1 轮出现；</li>
 *   <li>重试（{@code retryMessages}）不能把图丢掉：重试的是同一次请求的第二次尝试，
 *       用户没有重新选图。</li>
 * </ol>
 */
@SpringBootTest(classes = AgentTestApplication.class)
@Transactional
class LlmAgentAdapterVisionTest {

    /** 一张真 1×1 PNG（12 字节头 + 少量载荷就够断言） */
    private static final byte[] PNG_BYTES = Base64.getDecoder().decode(
            "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mP8z8AAAwAB/wH+RwAAAABJRU5ErkJggg==");

    @TempDir
    Path dataDir;

    @Autowired
    private KeyCipher cipher;

    @Autowired
    private CatalogService catalog;

    @Autowired
    private SettingsService settings;

    private Path publicDir;
    private Path imagePath;
    private ModelDef model;
    private AgentDef agent;

    @BeforeEach
    void setUp() throws Exception {
        publicDir = dataDir.resolve("workspaces/site_1/public");
        Files.createDirectories(publicDir);

        // 图片放在 uploads 下（与生产的落盘位置一致），不在 public/ 里 ——
        // 它是会话素材，不是站点内容
        Path uploadDir = dataDir.resolve("uploads/ses_1");
        Files.createDirectories(uploadDir);
        imagePath = uploadDir.resolve("att_test.png");
        Files.write(imagePath, PNG_BYTES);

        model = new ModelDef();
        model.setId("deepseek-flash");
        model.setName("DeepSeek Flash");
        model.setProvider("DEEPSEEK");
        model.setProtocols(new ArrayList<>(List.of("OPENAI", "ANTHROPIC")));
        model.setBaseUrl("https://api.deepseek.com");
        model.setApiKeyCipher(cipher.encrypt("sk-vision-test"));

        agent = new AgentDef();
        agent.setId("api-direct");
        agent.setName("自研 Loop");
        agent.setKind(AgentDef.KIND_LLM);
        agent.setProtocols(new ArrayList<>(List.of("OPENAI", "ANTHROPIC")));
    }

    @Test
    @DisplayName("★ 图片挂在唯一那条用户消息上：mime 是判定值、base64 是文件真实内容")
    void attachesImagesToTheUserMessage() throws Exception {
        ScriptedClient client = new ScriptedClient(List.of(
                toolReply(new ModelClient.ToolCall("call_write", "write_file",
                        "{\"path\":\"index.html\",\"content\":\"<html>橘猫</html>\"}")),
                new ModelClient.ChatReply("图里是一只橘猫。", 1200, 30, "stop", 0)));

        adapterFor(client).run(context("图里有什么？", List.of(attachment())), new Sink());

        List<ModelClient.Message> first = client.requests.get(0).messages();
        assertThat(first).as("只有一条用户消息（提示词 + 图）").hasSize(1);
        assertThat(first.get(0).role()).isEqualTo("user");
        assertThat(first.get(0).hasImages()).isTrue();
        assertThat(first.get(0).images()).hasSize(1);

        ModelClient.ImagePart image = first.get(0).images().get(0);
        assertThat(image.mime()).isEqualTo("image/png");
        assertThat(image.base64())
                .as("发出去的必须是磁盘上那几个字节的 base64")
                .isEqualTo(Base64.getEncoder().encodeToString(PNG_BYTES));
        assertThat(image.dataUrl()).startsWith("data:image/png;base64,");
        // 提示词正文也在同一条消息里（图和话不能拆成两条）
        assertThat(first.get(0).content()).contains("这次的要求").contains("图里有什么？");
    }

    @Test
    @DisplayName("★ 工具循环的后续轮次仍看得见图（那条用户消息一直留在 messages[0]）")
    void keepsImagesAcrossToolLoopRounds() throws Exception {
        ScriptedClient client = new ScriptedClient(List.of(
                toolReply(new ModelClient.ToolCall("call_write", "write_file",
                        "{\"path\":\"index.html\",\"content\":\"<html>橘猫</html>\"}")),
                new ModelClient.ChatReply("按图里的橘猫做了一版。", 1400, 40, "stop", 0)));

        adapterFor(client).run(context("照这张图做一版", List.of(attachment())), new Sink());

        assertThat(client.requests).as("工具循环要真的再问一次").hasSize(2);
        // 第 2 轮：messages[0] 还是那条带图的用户消息
        List<ModelClient.Message> second = client.requests.get(1).messages();
        assertThat(second.get(0).hasImages()).isTrue();
        assertThat(second.get(0).images().get(0).mime()).isEqualTo("image/png");
        // 而且第 2 条是 assistant 的工具调用 —— 它不带图（厂商对 assistant 带图 400）
        assertThat(second.get(1).role()).isEqualTo("assistant");
        assertThat(second.get(1).hasImages()).isFalse();
        // 产物真的写出来了（图片没有把工具循环搞坏）
        assertThat(publicDir.resolve("index.html")).exists();
    }

    @Test
    @DisplayName("★ 重试会把图片原样带过去（重试的是同一次请求，用户没有重新选图）")
    void retryKeepsImages() {
        ModelClient.ImagePart image = new ModelClient.ImagePart("image/png", "AAAA");
        List<ModelClient.Message> messages = List.of(
                ModelClient.Message.user("原来的提示词", List.of(image)),
                ModelClient.Message.assistant("好的"));

        List<ModelClient.Message> retried = LlmAgentAdapter.retryMessages(messages);

        assertThat(retried.get(0).content()).startsWith("【重试】");
        assertThat(retried.get(0).images())
                .as("丢掉图片的'重试'等于换成一个瞎猜的请求")
                .containsExactly(image);
        assertThat(retried.get(1).hasImages()).isFalse();
    }

    @Test
    @DisplayName("不带图的一轮：那条用户消息的 images 为空（既有行为不变）")
    void plainRunHasNoImages() throws Exception {
        ScriptedClient client = new ScriptedClient(List.of(
                toolReply(new ModelClient.ToolCall("call_write", "write_file",
                        "{\"path\":\"index.html\",\"content\":\"<html>页脚</html>\"}")),
                new ModelClient.ChatReply("改好了。", 100, 10, "stop", 0)));

        adapterFor(client).run(context("加个页脚", List.of()), new Sink());

        assertThat(client.requests.get(0).messages().get(0).hasImages()).isFalse();
        assertThat(client.requests.get(0).messages().get(0).images()).isEmpty();
    }

    @Test
    @DisplayName("★ kind=llm 的行为不变：仍然 base64 内联，且**不**把图复制进站点 _ref/")
    void llmEngineStillInlinesBase64AndNeverStagesIntoTheSite() throws Exception {
        // cli 适配器现在会在运行前把图复制进 public/_ref/（那是给"只能读工作目录"的
        // harness 用的）。自研 Loop 走的是请求体，不能也被搬一次：
        // 那会让站点里凭空多出用户没要求的文件，还会被一起发布出去。
        ScriptedClient client = new ScriptedClient(List.of(
                toolReply(new ModelClient.ToolCall("call_write", "write_file",
                        "{\"path\":\"index.html\",\"content\":\"<html>背景图</html>\"}")),
                new ModelClient.ChatReply("已经把它设成背景。", 900, 25, "stop", 0)));

        adapterFor(client).run(context("把这张图作为页面背景", List.of(attachment())), new Sink());

        ModelClient.ImagePart image = client.requests.get(0).messages().get(0).images().get(0);
        assertThat(image.dataUrl())
                .as("内联 base64 是这条路唯一正确的运图方式")
                .isEqualTo("data:image/png;base64," + Base64.getEncoder().encodeToString(PNG_BYTES));
        assertThat(publicDir.resolve("_ref"))
                .as("_ref/ 只属于 kind=cli；llm 一轮跑完站点里不该多出副本")
                .doesNotExist();
    }

    // ------------------------------------------------------------ 辅助

    private AttachmentFile attachment() {
        return new AttachmentFile("att_test", "参考图.png", "image/png",
                PNG_BYTES.length, imagePath);
    }

    private RunContext context(String userContent, List<AttachmentFile> images) {
        return new RunContext("u_1", "site_1", "我的站点", "个人作品", publicDir, agent, model, "",
                List.of(), userContent, 0, () -> false, images);
    }

    private LlmAgentAdapter adapterFor(ScriptedClient client) {
        return new LlmAgentAdapter(new ModelClientFactory(List.of(client)), new KeyRouter(cipher),
                new ModelProperties(Map.of()), settings, catalog);
    }

    private static ModelClient.ChatReply toolReply(ModelClient.ToolCall... calls) {
        return new ModelClient.ChatReply("", 300, 20, "tool_calls", 0, List.of(calls));
    }

    /** 按顺序回放的假客户端：把每次请求都留下来给断言看 */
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

    private static final class Sink implements EventSink {
        final List<ToolEvent> tools = new ArrayList<>();

        @Override
        public void status(String message) {
        }

        @Override
        public void tool(ToolEvent event) {
            tools.add(event);
        }

        @Override
        public void delta(String text) {
        }

        @Override
        public void usage(int totalTokens) {
        }
    }
}
