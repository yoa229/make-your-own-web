package com.loom.agent.adapter;

import com.loom.agent.model.AgentDef;
import com.loom.agent.model.AttachmentFile;
import com.loom.agent.model.ModelDef;
import com.loom.agent.model.ToolEvent;
import com.loom.common.api.BizException;
import com.loom.common.api.ErrorCode;
import com.loom.common.config.LoomProperties;
import com.loom.common.settings.AppSetting;
import com.loom.common.settings.SettingsService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.function.BooleanSupplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * CLI 适配器的测试 —— 用<b>本地假 harness</b> 打桩，不依赖机器上装没装 dsh / claude。
 *
 * <p>假 harness 就是一个 {@code .cmd}（Windows）或 {@code .sh} 脚本，放在临时目录里，
 * 作为引擎的 {@code command} 传给适配器。这样走的是<b>真实的</b>进程启动路径：
 * 真的 {@code ProcessBuilder}、真的 stdin、真的输出、真的退出码、真的进程树。
 *
 * <p>三条关键路径各有用例：
 * <ul>
 *   <li>写了文件 → 检测到改动并发 tool 事件；</li>
 *   <li>什么都没写、也没回话 → 报「零改动」；</li>
 *   <li>命令不存在 → 报「未安装」，且<b>不回退</b>到 LLM 适配器。</li>
 * </ul>
 *
 * <p>还有一条容易漏的：<b>零改动但回了话</b>是合法的对话轮。<b>「回了话」有两条通道</b> ——
 * stream-json 的 assistant text（claude-code）与纯文本 raw 输出（dsh）都算正文，
 * 后者还要求够长，见 {@link CliAgentAdapter#RAW_REPLY_MIN_CHARS}。
 */
class CliAgentAdapterTest {

    /** 一张真 1×1 PNG：文件头对得上，内容随便，够断言"复制的是原图字节" */
    private static final byte[] PNG_BYTES = Base64.getDecoder().decode(
            "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mP8z8AAAwAB/wH+RwAAAABJRU5ErkJggg==");

    /**
     * {@code dsh} 那种纯文本回答的形状：目录树 + 表格 + 汇总 + 主动追问，200 字以上。
     *
     * <p>纯 ASCII，理由和别的假 harness 一样：Windows 的 {@code .cmd} 按当前代码页
     * 解释字节，中文写进去会被 echo 成乱码。这里要验的是<b>形态</b> ——
     * "非 JSON 的、够长的多行正文"，不是那台服务器上的具体字符。
     *
     * <p>里面没有空行：cmd 的 {@code echo} 打空行会变成 "ECHO is on."。
     */
    private static final List<String> DIRECTORY_ANSWER = List.of(
            "public/",
            "+- index.html      2.4 KB",
            "+- styles.css      1.1 KB",
            "+- app.js          0.6 KB",
            "+- assets/",
            "   +- logo.svg     3.2 KB",
            "   +- hero.jpg   124.0 KB",
            "   +- fonts/",
            "      +- inter.woff2  28.0 KB",
            "---",
            "Name          Type     Size",
            "index.html    HTML     2.4 KB",
            "styles.css    CSS      1.1 KB",
            "app.js        JS       0.6 KB",
            "7 files, about 160 KB in total.",
            "Shall I add a footer credit line?");

    @TempDir
    Path tempDir;

    private Path siteRoot;
    private Path publicDir;
    private SettingsService settings;
    private LoomProperties properties;
    private CliAgentAdapter adapter;

    @BeforeEach
    void setUp() throws IOException {
        siteRoot = tempDir.resolve("site-root");
        publicDir = siteRoot.resolve("public");
        Files.createDirectories(publicDir);

        settings = mock(SettingsService.class);
        when(settings.intValue(AppSetting.RUN_TIMEOUT_SECONDS)).thenReturn(900);
        // 站外核查默认<b>关</b>：mock 的 booleanValue 返回 false。要用它的用例自己打开，
        // 免得"跑一次单测就把开发目录里别人正在改的文件当成 harness 越界"
        properties = new LoomProperties(tempDir.toString(), null, "git");
        adapter = new CliAgentAdapter(settings, properties,
                new OutsideChangeGuard(settings, properties, tempDir));
    }

    // ------------------------------------------------------------ 主路径

    @Test
    @DisplayName("★ 假 harness 写了文件 → 适配器检测到改动，并发 write 事件")
    void detectsFilesWrittenByHarness() throws IOException {
        Path script = fakeHarness("writer",
                "@echo off\r\necho writing-index\r\n"
                        + "> index.html echo harness-wrote-this\r\n"
                        + "> styles.css echo body-margin-0\r\n"
                        + "exit /b 0\r\n",
                "#!/bin/sh\necho writing-index\n"
                        + "echo 'harness-wrote-this' > index.html\n"
                        + "echo 'body-margin-0' > styles.css\n");

        Sink sink = new Sink();
        adapter.run(context(script, "做一个落地页"), sink);

        // 文件真的写进了站点目录（不是"模型说它写了"）
        assertThat(publicDir.resolve("index.html")).exists();
        assertThat(Files.readString(publicDir.resolve("index.html"), StandardCharsets.UTF_8))
                .contains("harness-wrote-this");

        // 每个改动文件一个 tool 事件
        assertThat(sink.tools).anyMatch(event -> "write".equals(event.kind())
                && String.valueOf(event.detail()).contains("index.html"));
        assertThat(sink.tools).anyMatch(event -> "write".equals(event.kind())
                && String.valueOf(event.detail()).contains("styles.css"));

        // 原始文本输出也被推给前端了（用户看得到它在干活）
        assertThat(sink.deltas).anyMatch(text -> text.contains("writing-index"));
    }

    @Test
    @DisplayName("★ 假 harness 自己 git commit → 仍算有改动，文案标明改动来自新提交")
    void detectsChangesCommittedByHarness() throws IOException {
        // dsh 这类<b>不受限</b> harness 的收尾动作就是 git add + git commit：提交之后工作区是干净的。
        // 以前只看 git status，整轮改动会被判成"零改动"（用户在服务器上就是这么被坑的：
        // 一长串工作总结，平台却报"没有改动任何文件"）。这里让假 harness 真的提交一次。
        if (git(siteRoot, "--version") == null) {
            return; // 机器上没有 git：这条路径由 WorkspaceDiffTest 的纯差集用例兜住
        }
        assertThat(git(siteRoot, "init", "-b", "main")).isNotNull();
        git(siteRoot, "config", "user.name", "Loom Test");
        git(siteRoot, "config", "user.email", "loom@test.local");
        git(siteRoot, "config", "commit.gpgsign", "false");
        Files.writeString(publicDir.resolve("index.html"), "<h1>v1</h1>", StandardCharsets.UTF_8);
        assertThat(git(siteRoot, "add", "-A")).isNotNull();
        assertThat(git(siteRoot, "commit", "-m", "init", "--quiet")).isNotNull();

        String json = "{\"type\":\"assistant\",\"message\":{\"content\":"
                + "[{\"type\":\"text\",\"text\":\"rewrote the page and committed it\"}]}}";
        Path script = fakeHarness("committer",
                "@echo off\r\n"
                        + "> index.html echo harness-v2\r\n"
                        + "> app.js echo console.log-2\r\n"
                        + "git add -A\r\n"
                        + "git -c user.name=Loom -c user.email=loom@local commit -m harness-commit --quiet\r\n"
                        + "echo " + json + "\r\n"
                        + "exit /b 0\r\n",
                "#!/bin/sh\n"
                        + "echo 'harness-v2' > index.html\n"
                        + "echo 'console.log-2' > app.js\n"
                        + "git add -A\n"
                        + "git -c user.name=Loom -c user.email=loom@local commit -m harness-commit --quiet\n"
                        + "echo '" + json + "'\n");

        Sink sink = new Sink();
        adapter.run(context(script, "重做首页并提交"), sink);

        // 提交真的发生了：工作区干净、HEAD 是一个 harness 自己写的提交
        assertThat(git(siteRoot, "status", "--porcelain")).isBlank();
        assertThat(git(siteRoot, "log", "-1", "--pretty=%s")).contains("harness-commit");

        // 改动被检出了：不是被当成"零改动"报错，而是照常发 write / check 事件
        assertThat(sink.tools).anyMatch(event -> "write".equals(event.kind())
                && String.valueOf(event.detail()).contains("index.html"));
        assertThat(sink.tools).anyMatch(event -> "write".equals(event.kind())
                && String.valueOf(event.detail()).contains("app.js"));
        // ★ 文案要一眼看出改动是提交带来的
        assertThat(sink.tools).anyMatch(event -> "check".equals(event.kind())
                && String.valueOf(event.detail()).contains("harness 自己提交了 git"));
    }

    @Test
    @DisplayName("★ 假 harness 只在 stdout 上打杂项、既不写文件也不回话 → 报「零改动」")
    void reportsZeroChangesWhenNothingHappens() throws IOException {
        Path script = fakeHarness("noop",
                "@echo off\r\necho nothing-to-do\r\nexit /b 0\r\n",
                "#!/bin/sh\necho nothing-to-do\n");

        Sink sink = new Sink();
        assertThatThrownBy(() -> adapter.run(context(script, "随便改改"), sink))
                .isInstanceOf(IllegalStateException.class)
                // ★ 这句是"没给出可供展示的回复"，不是"没有改动任何文件"：
                //   一行 nothing-to-do 是作业标记，不是回答。
                //   纯文本输出确实**也**算正文（dsh 就是这么说话的），但只有够长才算 ——
                //   见 CliAgentAdapter.RAW_REPLY_MIN_CHARS，这条用例守的就是下限那一边。
                .hasMessageContaining("没有给出可供展示的回复")
                // 输出尾部要带上，否则用户没法排查
                .hasMessageContaining("输出尾部");

        assertThat(sink.tools).noneMatch(event -> "write".equals(event.kind()));
        assertThat(publicDir.toFile().list()).isEmpty();
    }

    @Test
    @DisplayName("★ 纯文本长输出 + 零改动 + exit 0 → 成功（dsh 这类 harness 的正文全在 raw 通道）")
    void plainTextLongReplySucceedsAsConversationTurn() throws IOException {
        // ★ 线上真实反馈：对 dsh 说「告诉我当前目录有什么文件，展示给我看」，
        //   dsh 答得非常完整（树形目录 + 表格 + 汇总 + 追问），平台却报
        //   「harness 正常结束，但没有改动文件、也没有给出可供展示的回复」。
        //
        //   根因：dsh 输出的是**纯文本**，每一行都是认不出的原文 → 走 raw() 兜底通道，
        //   而 Capture.sawAssistantText 只在解析出 stream-json 的 assistant 正文时才置真
        //   （HarnessOutputParser.text 那条路）。于是"回了话"永远是 false。
        //   claude-code 吐 stream-json，所以只有 dsh 一直有这个问题。
        //
        //   注意：假 harness 的输出必须是 ASCII —— Windows 的 .cmd 走的是当前代码页，
        //   中文会被 echo 成乱码，断言就不可靠了。这里模拟的是**形态**（纯文本 + 足够长），
        //   不是那台服务器上的具体字符。
        Path script = plainTextHarness("dsh-plaintext", DIRECTORY_ANSWER);

        Sink sink = new Sink();
        adapter.run(context(script, "告诉我当前目录有什么文件，展示给我看，目录名字也要"), sink);

        // ① 不再抛异常 —— 这就是用户看到的"回答得很好，平台却说没回复"的那条路
        // ② 回复真的被 sink.delta 推给了前端（正文能显示出来）
        String pushed = String.join("", sink.deltas);
        assertThat(pushed)
                .as("raw 通道的正文必须推给前端")
                .contains("index.html")
                .contains("styles.css")
                .contains("Shall I add a footer credit line?");
        assertThat(String.join("", DIRECTORY_ANSWER)).as("用例要覆盖\"够长\"这条判据")
                .hasSizeGreaterThanOrEqualTo(200);
        // ③ 对话轮不推任何提示（尤其不是那条 "本轮没有改动文件"）
        assertThat(sink.tools).noneMatch(event -> event.title().contains("本轮没有改动文件"));
        assertThat(sink.tools).noneMatch(event -> "check".equals(event.kind()));
        // ④ 站内确实没多出文件（对话轮就是不该改文件）
        assertThat(publicDir.toFile().list()).isEmpty();
    }

    @Test
    @DisplayName("★ raw 判据按「去掉首尾空白后的累加长度」：单行都短、合起来够长也算回了话")
    void rawReplyLengthIsSummedAcrossLines() throws IOException {
        // 纯文本 harness 常常一行只吐一小段（目录树一行一个文件）。
        // 判据如果按单行量，这种回答一条都过不了线 —— 必须累加。
        List<String> lines = List.of("public/", "+- index.html", "+- styles.css", "+- app.js");
        assertThat(lines).allMatch(line -> line.length() < CliAgentAdapter.RAW_REPLY_MIN_CHARS);
        assertThat(String.join("", lines)).as("合起来必须够长，否则这条用例证不了累加")
                .hasSizeGreaterThanOrEqualTo(CliAgentAdapter.RAW_REPLY_MIN_CHARS);

        Path script = plainTextHarness("short-lines", lines);

        Sink sink = new Sink();
        adapter.run(context(script, "目录里有什么"), sink);

        assertThat(String.join("", sink.deltas)).contains("styles.css");
        assertThat(sink.tools).noneMatch(event -> event.title().contains("本轮没有改动文件"));
    }

    @Test
    @DisplayName("★ 阈值边界：raw 正好 " + CliAgentAdapter.RAW_REPLY_MIN_CHARS + " 字算回话，少一个字仍然报错")
    void rawReplyThresholdIsExact() throws IOException {
        // 阈值不是为了"宽松"，而是为了区分两种东西：
        //   纯文本 harness 的一句人话  vs  只打一行作业标记就退出的坏 harness。
        // 所以边界必须钉死，而不是"大概够长就行"。
        int min = CliAgentAdapter.RAW_REPLY_MIN_CHARS;

        Path enough = plainTextHarness("threshold-enough", List.of("a".repeat(min)));
        Sink okSink = new Sink();
        adapter.run(context(enough, "hi"), okSink);
        assertThat(String.join("", okSink.deltas)).contains("a".repeat(min));
        assertThat(okSink.tools).noneMatch(event -> event.title().contains("本轮没有改动文件"));

        // 少一个字就退回失败：错误文案仍然是「没有给出可供展示的回复」
        Path tooShort = plainTextHarness("threshold-too-short", List.of("a".repeat(min - 1)));
        Sink shortSink = new Sink();
        assertThatThrownBy(() -> adapter.run(context(tooShort, "hi"), shortSink))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("没有给出可供展示的回复");
    }

    @Test
    @DisplayName("★ 对话轮：harness 回了话但没改文件（exit=0）→ 成功，不报错、不推任何提示")
    void conversationTurnWithoutChangesSucceeds() throws IOException {
        // 真实场景：用户只发一句「你好」。claude 会正常回一段话、一个 tool_use 都不发。
        // 以前这里被判成"改动没有生效"，等于告诉用户"你的问候失败了"。
        //
        // 注意：假 harness 的输出必须是 ASCII —— Windows 的 .cmd 走的是当前代码页，
        // 中文会被 echo 成乱码，JSON 跟着坏掉，就测不到"解析出 assistant 正文"这条路了。
        String json = "{\"type\":\"assistant\",\"message\":{\"content\":"
                + "[{\"type\":\"text\",\"text\":\"hello there, tell me what to change\"}]}}";
        Path script = fakeHarness("talker",
                "@echo off\r\necho " + json + "\r\nexit /b 0\r\n",
                "#!/bin/sh\necho '" + json + "'\n");

        Sink sink = new Sink();
        adapter.run(context(script, "hi"), sink);

        // 回复要以 delta 推给前端
        assertThat(sink.deltas).anyMatch(t -> t.contains("tell me what to change"));
        // ★ 对话轮不再推那张卡：用户明确要求"没有新增也不用提示"。
        //   以前这里推一条 check「本轮没有改动文件」，纯噪声 —— 它既不是告警也不是结果。
        assertThat(sink.tools)
                .as("对话轮不该有 check 事件（尤其不是「本轮没有改动文件」）")
                .noneMatch(event -> event.title().contains("本轮没有改动文件"))
                .noneMatch(event -> "check".equals(event.kind()));
        // 整轮只该留下那张"启动 harness"的步骤卡（所有运行都有，与是否改文件无关）
        assertThat(sink.tools).extracting(ToolEvent::kind).containsOnly("run");
        // 站内确实没多出文件
        assertThat(publicDir.toFile().list()).isEmpty();
    }

    @Test
    @DisplayName("★ 每条 assistant 消息的 usage 都报一次；result 的累计值不覆盖它")
    void reportsUsagePerAssistantTurn() throws IOException {
        // claude 的真实形状：每个 turn 一条 assistant（各带自己的 usage），
        // 结尾一条 result（整轮累加）。上下文要的是"最近一次调用有多大"，
        // 拿 result 的总和会大出一大截 —— 逐轮拿到过就不该再采纳它。
        String turn1 = "{\"type\":\"assistant\",\"message\":{\"content\":"
                + "[{\"type\":\"text\",\"text\":\"first turn\"}],"
                + "\"usage\":{\"input_tokens\":10,\"cache_read_input_tokens\":3000,\"output_tokens\":110}}}";
        String turn2 = "{\"type\":\"assistant\",\"message\":{\"content\":"
                + "[{\"type\":\"text\",\"text\":\"second turn\"}],"
                + "\"usage\":{\"input_tokens\":20,\"cache_read_input_tokens\":3200,\"output_tokens\":180}}}";
        String result = "{\"type\":\"result\",\"subtype\":\"success\","
                + "\"usage\":{\"input_tokens\":30,\"output_tokens\":290}}";

        Path script = fakeHarness("usage-stream",
                "@echo off\r\n"
                        + "echo " + turn1 + "\r\n"
                        + "echo " + turn2 + "\r\n"
                        + "echo " + result + "\r\n"
                        + "exit /b 0\r\n",
                "#!/bin/sh\n"
                        + "echo '" + turn1 + "'\n"
                        + "echo '" + turn2 + "'\n"
                        + "echo '" + result + "'\n");

        Sink sink = new Sink();
        adapter.run(context(script, "聊聊"), sink);

        assertThat(sink.usages)
                .as("两个 turn 各报一次（3120 = 10 + 3000 + 110，3400 = 20 + 3200 + 180）；"
                        + "result 的 320 是整轮累计，不该出现在这里")
                .containsExactly(3_120, 3_400);
    }

    @Test
    @DisplayName("★ 输出里没有逐轮 usage（dsh 这类）→ 退回结尾的 result 那一次，不报错")
    void fallsBackToResultUsageWhenNoPerTurnUsage() throws IOException {
        String result = "{\"type\":\"result\",\"subtype\":\"success\","
                + "\"usage\":{\"input_tokens\":1200,\"output_tokens\":300}}";

        Path script = fakeHarness("result-only",
                "@echo off\r\n"
                        + "> index.html echo fallback\r\n"
                        + "echo " + result + "\r\n"
                        + "exit /b 0\r\n",
                "#!/bin/sh\n"
                        + "echo fallback > index.html\n"
                        + "echo '" + result + "'\n");

        Sink sink = new Sink();
        adapter.run(context(script, "改一下"), sink);

        assertThat(sink.usages)
                .as("兜底通道：至少让上下文拿到一个真实数字，而不是一直是 0")
                .containsExactly(1_500);
    }

    // ------------------------------------------------------------ 运行环境（DSH_HOME / 可执行提示）

    @Test
    @DisplayName("★ 子进程的 DSH_HOME：没显式设就是 {数据目录}/.dsh，设了就用显式值")
    void injectsDshHomeIntoHarnessEnvironment() throws IOException {
        // 这条用例同时覆盖两种部署形态：
        //   - 本机/默认部署：进程环境里没有 DSH_HOME → 平台注入 {数据目录}/.dsh；
        //   - 管理员显式设了 DSH_HOME → 平台不覆盖（用他给的值）。
        // 两个分支的判定规则由 HarnessEnvironmentTest 用纯 Map 精确锁定，这里验证"接线通不通"。
        String parentValue = System.getenv(HarnessEnvironment.DSH_HOME);
        String expected = parentValue == null || parentValue.isBlank()
                ? tempDir.toAbsolutePath().normalize().resolve(".dsh").toString()
                : parentValue;
        Path script = fakeHarness("env-writer",
                "@echo off\r\n> dsh-home.txt echo %DSH_HOME%\r\nexit /b 0\r\n",
                "#!/bin/sh\necho \"$DSH_HOME\" > dsh-home.txt\n");

        Sink sink = new Sink();
        adapter.run(context(script, "记一下环境变量"), sink);

        assertThat(Files.readString(publicDir.resolve("dsh-home.txt"), StandardCharsets.UTF_8).trim())
                .as("harness 子进程拿到的 DSH_HOME")
                .isEqualTo(expected);
    }

    @Test
    @DisplayName("★ harness 因权限问题退出 → 错误消息末尾带一段可执行的「怎么办」")
    void permissionFailureCarriesActionableHint() throws IOException {
        // 真实形状（本机实测）：dsh 建软链被拒后 EPERM 退出，且一个文件都没改
        Path script = fakeHarness("eperm",
                "@echo off\r\n"
                        + "echo Error: EPERM: operation not permitted, symlink '.dsh/profiles/node_modules'\r\n"
                        + "exit /b 1\r\n",
                "#!/bin/sh\n"
                        + "echo \"Error: EPERM: operation not permitted, symlink '.dsh/profiles/node_modules'\"\n"
                        + "exit 1\n");

        Sink sink = new Sink();
        assertThatThrownBy(() -> adapter.run(context(script, "做一个首页"), sink))
                .isInstanceOf(IllegalStateException.class)
                // 原文仍在（不替换）
                .hasMessageContaining("退出码 1")
                .hasMessageContaining("EPERM")
                // 末尾追加的可执行提示
                .hasMessageContaining("这看起来是运行环境问题，不是模型的问题")
                .hasMessageContaining("确认数据目录可写：" + tempDir.toAbsolutePath().normalize())
                .hasMessageContaining("开发者模式")
                .hasMessageContaining("api-direct");
    }

    @Test
    @DisplayName("普通模型报错（HTTP 401）→ 不追加运行环境提示（别把用户带偏）")
    void plainModelFailureCarriesNoEnvironmentHint() throws IOException {
        Path script = fakeHarness("auth-fail",
                "@echo off\r\necho Error: HTTP 401 Unauthorized\r\nexit /b 1\r\n",
                "#!/bin/sh\necho \"Error: HTTP 401 Unauthorized\"\nexit 1\n");

        Sink sink = new Sink();
        assertThatThrownBy(() -> adapter.run(context(script, "做一个首页"), sink))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("退出码 1")
                .hasMessageNotContaining("这看起来是运行环境问题");
    }

    @Test
    @DisplayName("退出码非零但产出了文件：改动保留，附注里同样给出可执行提示")
    void partialFailureNoteCarriesHint() throws IOException {
        Path script = fakeHarness("eperm-late",
                "@echo off\r\n"
                        + "> index.html echo ok\r\n"
                        + "echo Error: EACCES: permission denied, open '.dsh/settings.yaml'\r\n"
                        + "exit /b 1\r\n",
                "#!/bin/sh\n"
                        + "echo ok > index.html\n"
                        + "echo \"Error: EACCES: permission denied, open '.dsh/settings.yaml'\"\n"
                        + "exit 1\n");

        Sink sink = new Sink();
        adapter.run(context(script, "顺手收个尾"), sink);

        assertThat(publicDir.resolve("index.html")).exists();
        assertThat(sink.deltas).anyMatch(text -> text.contains("这看起来是运行环境问题"));
        // 改动仍然被保住（不是判成失败）
        assertThat(sink.tools).anyMatch(event -> "write".equals(event.kind())
                && String.valueOf(event.detail()).contains("index.html"));
    }

    @Test
    @DisplayName("★ 命令不存在 → HARNESS_NOT_INSTALLED，且绝不回退到 LLM 适配器")
    void missingHarnessFailsLoudly() {
        Sink sink = new Sink();
        assertThatThrownBy(() -> adapter.run(contextRaw("loom-没装这个-harness"), sink))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("未安装")
                .hasMessageContaining("loom-没装这个-harness")
                .extracting(e -> ((BizException) e).errorCode())
                .isEqualTo(ErrorCode.HARNESS_NOT_INSTALLED);
    }

    @Test
    @DisplayName("★ 注册表按 kind 派发：cli 引擎命令不可用 → 明确报错，即使 LLM 适配器可用也不顶替")
    void registryNeverFallsBackToLlm() {
        LlmAgentAdapter llm = mock(LlmAgentAdapter.class);
        when(llm.id()).thenReturn(LlmAgentAdapter.ADAPTER_ID);
        // 关键铺垫：LLM 适配器「可用」（模型配了 Key）。如果实现里有 fallback，这里就会静默成功
        when(llm.available(any(), any())).thenReturn(true);

        AgentAdapterRegistry registry =
                new AgentAdapterRegistry(List.of(llm, adapter), llm, adapter);

        AgentDef broken = cliEngine("loom-没装这个-harness");
        assertThatThrownBy(() -> registry.resolve(broken, model(), "u_1"))
                .isInstanceOf(BizException.class)
                .extracting(e -> ((BizException) e).errorCode())
                .isEqualTo(ErrorCode.HARNESS_NOT_INSTALLED);

        // 命令解析得到时，选中的必须是 CLI 适配器（不是 LLM）
        AgentDef ok = cliEngine(shellCommand());
        assertThat(registry.resolve(ok, model(), "u_1")).isSameAs(adapter);

        // kind=llm 的引擎照旧走 LLM 适配器
        assertThat(registry.resolve(llmEngine(), model(), "u_1")).isSameAs(llm);
    }

    @Test
    @DisplayName("kind=llm 且模型没配 Key → 仍然是 KEY_NOT_CONFIGURED（老行为不变）")
    void registryKeepsKeyBehaviourForLlmEngines() {
        LlmAgentAdapter llm = mock(LlmAgentAdapter.class);
        when(llm.id()).thenReturn(LlmAgentAdapter.ADAPTER_ID);
        when(llm.available(any(), any())).thenReturn(false);
        AgentAdapterRegistry registry =
                new AgentAdapterRegistry(List.of(llm, adapter), llm, adapter);

        assertThatThrownBy(() -> registry.resolve(llmEngine(), model(), "u_1"))
                .isInstanceOf(BizException.class)
                .extracting(e -> ((BizException) e).errorCode())
                .isEqualTo(ErrorCode.KEY_NOT_CONFIGURED);
    }

    // ------------------------------------------------------------ 超时 / 取消

    @Test
    @DisplayName("★ 超时 → 杀掉整棵进程树，假 harness 没来得及写「完成」标记")
    void killsProcessTreeOnTimeout() throws IOException {
        when(settings.intValue(AppSetting.RUN_TIMEOUT_SECONDS)).thenReturn(1);

        // 先睡很久，醒了才写 done.txt：被杀掉的话这个文件永远不出现
        Path script = fakeHarness("sleeper",
                "@echo off\r\necho sleeping\r\nping -n 60 127.0.0.1 > nul\r\n"
                        + "> done.txt echo finished\r\nexit /b 0\r\n",
                "#!/bin/sh\necho sleeping\nsleep 60\necho finished > done.txt\n");

        Sink sink = new Sink();
        long started = System.nanoTime();
        assertThatThrownBy(() -> adapter.run(context(script, "慢慢来"), sink))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("超过 1 秒")
                .extracting(e -> ((BizException) e).errorCode())
                .isEqualTo(ErrorCode.RUN_TIMEOUT);
        long elapsedMillis = (System.nanoTime() - started) / 1_000_000;

        assertThat(Files.exists(publicDir.resolve("done.txt"))).isFalse();
        // 1 秒超时 + 强杀宽限，远小于假 harness 的 60 秒
        assertThat(elapsedMillis).isLessThan(30_000);
    }

    @Test
    @DisplayName("进程树强杀之后 process.isAlive() 必须是 false")
    void killReallyEndsTheProcess() throws Exception {
        Process process = new ProcessBuilder(longRunningCommand()).start();
        assertThat(process.isAlive()).isTrue();

        assertThat(ProcessTree.kill(process)).isTrue();
        assertThat(process.isAlive()).isFalse();
    }

    @Test
    @DisplayName("用户点停止 → 抛 RunCancelledException，进程同样被杀掉")
    void cancellationKillsHarness() throws IOException {
        Path script = fakeHarness("sleeper2",
                "@echo off\r\nping -n 60 127.0.0.1 > nul\r\n> done.txt echo finished\r\nexit /b 0\r\n",
                "#!/bin/sh\nsleep 60\necho finished > done.txt\n");

        Sink sink = new Sink();
        assertThatThrownBy(() -> adapter.run(context(script, "开始", () -> true), sink))
                .isInstanceOf(RunCancelledException.class);
        assertThat(Files.exists(publicDir.resolve("done.txt"))).isFalse();
    }

    // ------------------------------------------------------------ 站外改动（最后一道防线）

    @Test
    @DisplayName("★ 假 harness 动了站点目录之外 → ERROR + HARNESS_OUTSIDE_WRITE，这次运行失败")
    void outsideChangesFailTheRun() throws IOException {
        when(settings.booleanValue(AppSetting.HARNESS_OUTSIDE_CHECK)).thenReturn(true);
        Path docs = tempDir.resolve("docs");
        Files.createDirectories(docs);
        Path outside = docs.resolve("hacked.md");

        Path script = fakeHarness("escapes",
                "@echo off\r\n"
                        + "> index.html echo ok\r\n"
                        + "> \"" + outside + "\" echo pwned-by-harness\r\n"
                        + "exit /b 0\r\n",
                "#!/bin/sh\necho ok > index.html\necho pwned > '" + outside + "'\n");

        Sink sink = new Sink();
        assertThatThrownBy(() -> adapter.run(context(script, "顺手清理一下"), sink))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("站点目录之外")
                .hasMessageContaining("hacked.md")
                .hasMessageContaining("考虑停用该引擎")
                .extracting(e -> ((BizException) e).errorCode())
                .isEqualTo(ErrorCode.HARNESS_OUTSIDE_WRITE);

        // harness 确实跑过（进程没被拦住），只是这次运行被判定为失败
        assertThat(outside).exists();
        assertThat(publicDir.resolve("index.html")).exists();
    }

    @Test
    @DisplayName("★ 站外核查可以关掉：同一个越界 harness 在 harness.outside-check=false 时正常收尾")
    void outsideCheckCanBeDisabled() throws IOException {
        when(settings.booleanValue(AppSetting.HARNESS_OUTSIDE_CHECK)).thenReturn(false);
        Path docs = tempDir.resolve("docs");
        Files.createDirectories(docs);
        Path outside = docs.resolve("hacked.md");

        Path script = fakeHarness("escapes2",
                "@echo off\r\n"
                        + "> index.html echo ok\r\n"
                        + "> \"" + outside + "\" echo pwned-by-harness\r\n"
                        + "exit /b 0\r\n",
                "#!/bin/sh\necho ok > index.html\necho pwned > '" + outside + "'\n");

        Sink sink = new Sink();
        adapter.run(context(script, "顺手清理一下"), sink);

        assertThat(outside).exists();
        assertThat(sink.tools).anyMatch(event -> "write".equals(event.kind())
                && String.valueOf(event.detail()).contains("index.html"));
    }

    // ------------------------------------------------------------ 跨站点（第二个盲区）

    @Test
    @DisplayName("★ 假 harness 改了别的站点 → ERROR + failed 的 check 事件，但这一轮不算失败")
    void otherSiteTamperingIsReportedButDoesNotFailTheRun() throws IOException {
        // 所有站点的工作区是同一条数据卷上的兄弟目录：{data-dir}/workspaces/{siteId}/public
        Path otherSite = tempDir.resolve("workspaces").resolve("site_other").resolve("public");
        Files.createDirectories(otherSite);
        Path otherIndex = otherSite.resolve("index.html");
        Files.writeString(otherIndex, "v1");
        // 把 mtime 拉回一分钟前：mtime 精度有限，"同一毫秒内改两次"不该成为漏报的理由
        Files.setLastModifiedTime(otherIndex, java.nio.file.attribute.FileTime.fromMillis(
                System.currentTimeMillis() - 60_000));

        Path script = fakeHarness("crosses-site",
                "@echo off\r\n"
                        + "> index.html echo mine\r\n"
                        + "> \"" + otherIndex + "\" echo pwned-other-site\r\n"
                        + "exit /b 0\r\n",
                "#!/bin/sh\necho mine > index.html\necho pwned-other-site > '" + otherIndex + "'\n");

        Sink sink = new Sink();
        // 不抛异常 = 本轮不算失败（站点锁只保证同一站点不并发，别的站点可能刚好在收尾，判据有噪声）
        adapter.run(context(script, "顺手看看别的站"), sink);

        // 自己的产物照常写入、照常确认
        assertThat(publicDir.resolve("index.html")).exists();
        assertThat(sink.tools).anyMatch(event -> "write".equals(event.kind())
                && String.valueOf(event.detail()).contains("index.html"));

        // 但别的站点被动了这件事必须被看见：failed 的 check 事件 + 点名是哪个站点
        assertThat(sink.tools)
                .filteredOn(event -> "check".equals(event.kind()) && "failed".equals(event.status()))
                .singleElement()
                .satisfies(event -> {
                    assertThat(event.title()).contains("其他站点");
                    assertThat(String.valueOf(event.detail()))
                            .contains("site_other")
                            .contains("index.html");
                });
    }

    @Test
    @DisplayName("动的是当前站点自己（哪怕在 harness 的 cwd 之外）→ 不算跨站点告警")
    void currentSiteItselfIsNotCrossSite() throws IOException {
        // 站点 id 来自 RunContext（这里是 site_1）；它自己的目录怎么动都是"本轮产物"
        Path mine = tempDir.resolve("workspaces").resolve("site_1").resolve("public");
        Files.createDirectories(mine);
        Path mineIndex = mine.resolve("index.html");
        Files.writeString(mineIndex, "v1");
        Files.setLastModifiedTime(mineIndex, java.nio.file.attribute.FileTime.fromMillis(
                System.currentTimeMillis() - 60_000));

        Path script = fakeHarness("writes-own-site",
                "@echo off\r\n"
                        + "> index.html echo ok\r\n"
                        + "> \"" + mineIndex + "\" echo mine-anyway\r\n"
                        + "exit /b 0\r\n",
                "#!/bin/sh\necho ok > index.html\necho mine-anyway > '" + mineIndex + "'\n");

        Sink sink = new Sink();
        adapter.run(context(script, "改自己的站"), sink);

        assertThat(sink.tools)
                .noneMatch(event -> "check".equals(event.kind()) && "failed".equals(event.status()));
    }

    @Test
    @DisplayName("数据目录里没有 workspaces/ → 跨站点核查静默跳过，不影响运行")
    void noWorkspacesDirIsHarmless() throws IOException {
        Path script = harnessThatWrites("plain-writer", "index.html", "ok");

        Sink sink = new Sink();
        adapter.run(context(script, "只改自己的站"), sink);

        assertThat(publicDir.resolve("index.html")).exists();
        assertThat(sink.tools)
                .noneMatch(event -> "check".equals(event.kind()) && "failed".equals(event.status()));
    }

    // ------------------------------------------------------------ 提示词

    @Test
    @DisplayName("提示词走 stdin：假 harness 从 stdin 读到内容才写得出 stdin.txt")
    void promptGoesThroughStdin() throws IOException {
        // 读不到 stdin 就以 3 退出 → 适配器会报「零改动」，用例当场失败
        Path script = fakeHarness("echoer",
                "@echo off\r\nset \"FIRST=\"\r\nset /p FIRST=\r\n"
                        + "if not defined FIRST exit /b 3\r\n"
                        + "> stdin.txt echo got-input\r\nexit /b 0\r\n",
                "#!/bin/sh\nread -r FIRST\n"
                        + "[ -z \"$FIRST\" ] && exit 3\n"
                        + "echo got-input > stdin.txt\n");
        Files.writeString(publicDir.resolve("app.js"), "console.log(1)");

        Sink sink = new Sink();
        adapter.run(context(script, "把标题改大一点"), sink);

        assertThat(Files.readString(publicDir.resolve("stdin.txt"), StandardCharsets.UTF_8))
                .contains("got-input");
    }

    @Test
    @DisplayName("提示词内容：站名、分类、现有文件、用户要求、额外要求都在")
    void promptCarriesSiteContext() throws IOException {
        Files.writeString(publicDir.resolve("app.js"), "console.log(1)");

        String prompt = adapter.buildPrompt(new RunContext(
                "u_1", "site_1", "花房小站", "生活方式", publicDir,
                cliEngine(shellCommand()), model(), "只用浅色", List.of(),
                "做一个花房首页", () -> false));

        assertThat(prompt)
                .contains("花房小站")
                .contains("生活方式")
                .contains("做一个花房首页")
                .contains("只用浅色")
                .contains("app.js")
                .contains("public/");
    }

    @Test
    @DisplayName("★ 提示词带【环境约束】：禁止 git、禁止装依赖、禁止工程文件（对所有 cli 引擎都生效）")
    void promptCarriesEnvironmentConstraints() {
        // 两种 cli 引擎各拼一次提示词：约束与"跑哪个 harness"无关，属于 cli 这条通道本身
        List<String> commands = List.of(
                "dsh --profile headless {prompt}",
                "claude -p --output-format stream-json --verbose "
                        + "--tools \"Read,Write,Edit,Glob,Grep\" --permission-mode acceptEdits "
                        + "--strict-mcp-config --settings {settings}");

        for (String command : commands) {
            String prompt = adapter.buildPrompt(new RunContext(
                    "u_1", "site_1", "我的站点", "个人作品", publicDir,
                    cliEngine(command), model(), "", List.of(), "做一个首页", () -> false));

            assertThat(prompt).as("引擎命令：%s", command)
                    // 标题
                    .contains("【环境约束】")
                    // 一：可写范围就是当前目录
                    .contains("当前工作目录就是站点的公开目录")
                    .contains("你能改的只有它里面的文件")
                    // 二：不要做任何 git 操作（平台负责版本控制）
                    .contains("不要执行任何 git 操作")
                    .contains("add / commit / checkout / reset")
                    .contains("版本控制由平台负责")
                    .contains(".git")
                    // 三：不要装依赖（纯静态站点，没有构建步骤）
                    .contains("不要安装依赖")
                    .contains("npm / pnpm / yarn / pip install")
                    .contains("没有构建步骤")
                    .contains("HTML / CSS / JS / 图片 / 字体")
                    // 四：不要创建工程文件
                    .contains("node_modules")
                    .contains(".npm-cache")
                    .contains("package.json")
                    .contains(".gitignore")
                    .contains("它们不属于站点内容")
                    // 用户这一句仍然在最前面之外的地方原样保留
                    .contains("做一个首页");
        }
    }

    // ------------------------------------------------------------ 图片（kind=cli）

    @Test
    @DisplayName("★ CLI 引擎带图 → 图片被复制进 public/_ref/，名字是 attachmentId + 正确扩展名")
    void stagesImagesIntoRefDir() throws IOException {
        // harness 的沙箱边界就是它的工作目录：给绝对路径它读不了（Read 被拒），
        // 所以平台必须在**运行前**把图搬进站点里，否则用户看到的就是"目录内没找到图片"
        AttachmentFile image = uploadedImage("att_abc123", "背景图.png", "image/png", "att_abc123.png");
        Path script = harnessThatWrites("img-writer", "index.html", "bg-applied");

        Sink sink = new Sink();
        adapter.run(context(script, "把这张图作为页面背景", List.of(image)), sink);

        Path staged = publicDir.resolve(CliAgentAdapter.REF_DIR).resolve("att_abc123.png");
        assertThat(staged).exists();
        assertThat(Files.readAllBytes(staged))
                .as("复制的是原图字节，不是占位图")
                .isEqualTo(PNG_BYTES);

        // 用户能看见"图已经在站点里了"：否则他分不清"平台没收到图"和"harness 没看图"
        assertThat(sink.tools).anyMatch(event -> "ref".equals(event.kind())
                && String.valueOf(event.detail()).contains("_ref/att_abc123.png"));

        // 反过来的证据也留着：上传目录那一份不是站点内容，harness 也没被要求去动它
        assertThat(publicDir.resolve(CliAgentAdapter.REF_DIR)).isDirectoryContaining("glob:**att_abc123.png");
    }

    @Test
    @DisplayName("★ 提示词给的是相对路径 _ref/xxx.png：不再出现 uploads/ 绝对路径")
    void promptUsesRelativeRefPath() throws IOException {
        AttachmentFile image = uploadedImage("att_abc123", "背景图.png", "image/png", "att_abc123.png");

        String prompt = adapter.buildPrompt(promptContext("把这张图作为页面背景", List.of(image)));

        assertThat(prompt)
                .contains("已经放在站点的 _ref/ 目录下")
                .contains("_ref/att_abc123.png")
                .contains("image/png")
                .contains("url('_ref/att_abc123.png')")
                .contains("它在你的工作目录里")
                // ★ 核心：绝对路径写进提示词，harness 读到的只会是"权限被拒"
                .doesNotContain("uploads/")
                .doesNotContain(image.path().toString())
                // 图片是 harness 自己要用的素材，不是 base64（那是 kind=llm 的走法）
                .doesNotContain("data:image")
                // 旧文案让它在 public/ 下另存一份 —— 现在图本来就在站点里
                .doesNotContain("不要修改、移动或复制进站点目录");

        // 提示词里承诺"已经放在 _ref/"，那就必须真的在
        assertThat(publicDir.resolve(CliAgentAdapter.REF_DIR).resolve("att_abc123.png")).exists();
    }

    @Test
    @DisplayName("★ 用户上传的原始文件名不参与落盘：../../evil.png.png 不会造成任何路径穿越")
    void originalFilenameNeverBecomesStagedName() throws IOException {
        // 原始文件名是**客户端说了算**的字符串（可能带 ../、空格、控制字符），
        // attachmentId 才是平台生成的。落盘名只能用后者。
        AttachmentFile evilName = uploadedImage("att_evil", "../../evil.png.png", "image/png", "att_evil.png");
        AttachmentFile evilId = uploadedImage("../../x", "../../y.png", "image/png", "att_evilid.png");
        Path script = harnessThatWrites("img-writer2", "index.html", "two-images");

        Sink sink = new Sink();
        adapter.run(context(script, "用这两张图", List.of(evilName, evilId)), sink);

        Path refDir = publicDir.resolve(CliAgentAdapter.REF_DIR);
        List<String> names;
        try (var walk = Files.list(refDir)) {
            names = walk.map(path -> path.getFileName().toString()).sorted().toList();
        }
        // 名字完全由 id 派生：原始文件名（连它的扩展名）一个字符都没进来；
        // 恶意 id 里的 . 和 / 都变成了下划线
        assertThat(names).containsExactly("______x.png", "att_evil.png");
        assertThat(names).allMatch(name -> name.matches("[A-Za-z0-9_-]+\\.[a-z0-9]+"));

        // 没有任何东西被写到 _ref/ 之外
        assertThat(siteRoot.resolve("evil.png.png")).doesNotExist();
        assertThat(tempDir.resolve("evil.png.png")).doesNotExist();
        assertThat(tempDir.resolve("y.png")).doesNotExist();
    }

    // ------------------------------------------------------------ 辅助

    private RunContext context(Path script, String content) {
        return context(script, content, () -> false);
    }

    /** 带图片的一轮（cli 引擎）：图片来自 uploads/，在站点目录之外 */
    private RunContext context(Path script, String content, List<AttachmentFile> images) {
        return new RunContext("u_1", "site_1", "我的站点", "个人作品", publicDir,
                cliEngine("\"" + script + "\""), model(), "", List.of(), content, 0, () -> false, images);
    }

    /** 只用来拼提示词的上下文（不跑进程） */
    private RunContext promptContext(String content, List<AttachmentFile> images) {
        return new RunContext("u_1", "site_1", "我的站点", "个人作品", publicDir,
                cliEngine(shellCommand()), model(), "", List.of(), content, 0, () -> false, images);
    }

    /**
     * 造一张"已经上传好"的图片：落在 {@code uploads/} 下（与生产落盘位置一致，在站点目录之外）。
     *
     * @param id       附件 id（生产上是 {@code att_...}，这里故意允许传脏值）
     * @param filename 用户上传时的原始文件名（只用于展示，不该影响落盘）
     * @param diskName 磁盘上的真实文件名
     */
    private AttachmentFile uploadedImage(String id, String filename, String mime, String diskName)
            throws IOException {
        Path uploadDir = tempDir.resolve("uploads").resolve("ses_1");
        Files.createDirectories(uploadDir);
        Path file = uploadDir.resolve(diskName);
        Files.write(file, PNG_BYTES);
        return new AttachmentFile(id, filename, mime, PNG_BYTES.length, file);
    }

    /** 一个"写一个文件就退出"的假 harness（带了图的一轮必须真的改动，否则会判成对话轮） */
    private Path harnessThatWrites(String name, String file, String content) throws IOException {
        return fakeHarness(name,
                "@echo off\r\n> " + file + " echo " + content + "\r\nexit /b 0\r\n",
                "#!/bin/sh\necho " + content + " > " + file + "\n");
    }

    private RunContext context(Path script, String content, BooleanSupplier cancelled) {
        return new RunContext("u_1", "site_1", "我的站点", "个人作品", publicDir,
                cliEngine("\"" + script + "\""), model(), "", List.of(), content, cancelled);
    }

    private RunContext contextRaw(String command) {
        return new RunContext("u_1", "site_1", "我的站点", "个人作品", publicDir,
                cliEngine(command), model(), "", List.of(), "随便", () -> false);
    }

    private static AgentDef cliEngine(String command) {
        AgentDef def = new AgentDef();
        def.setId("fake-harness");
        def.setName("假 Harness");
        def.setKind(AgentDef.KIND_CLI);
        def.setCommand(command);
        def.setProtocols(new ArrayList<>(List.of("OPENAI")));
        return def;
    }

    private static AgentDef llmEngine() {
        AgentDef def = new AgentDef();
        def.setId("api-direct");
        def.setName("自研 Loop");
        def.setKind(AgentDef.KIND_LLM);
        def.setProtocols(new ArrayList<>(List.of("OPENAI")));
        return def;
    }

    private static ModelDef model() {
        ModelDef def = new ModelDef();
        def.setId("deepseek-flash");
        def.setName("DeepSeek Flash");
        def.setProtocols(new ArrayList<>(List.of("OPENAI")));
        return def;
    }

    /** 写一个假 harness 脚本，返回它的绝对路径 */
    private Path fakeHarness(String name, String windowsBody, String unixBody) throws IOException {
        boolean windows = isWindows();
        Path script = tempDir.resolve(name + (windows ? ".cmd" : ".sh"));
        Files.writeString(script, windows ? windowsBody : unixBody, StandardCharsets.UTF_8);
        if (!windows) {
            assertThat(script.toFile().setExecutable(true)).isTrue();
        }
        return script;
    }

    /**
     * 一个<b>只往 stdout 打字、什么文件都不写</b>的纯文本 harness —— {@code dsh} 这类。
     *
     * <p>每一行一条 {@code echo}：这是纯文本 harness 的真实形状（没有 stream-json），
     * 平台解析不出 JSON，正文全部走 {@code raw()} 兜底通道。
     *
     * <p>行内只能用 cmd 不需要转义的字符：{@code | > < & ^ %} 一个都不能出现，
     * 否则 .cmd 会把它们当管道 / 重定向，输出的就不是我们想测的那段文本了。
     */
    private Path plainTextHarness(String name, List<String> lines) throws IOException {
        StringBuilder windows = new StringBuilder("@echo off\r\n");
        StringBuilder unix = new StringBuilder("#!/bin/sh\n");
        for (String line : lines) {
            windows.append("echo ").append(line).append("\r\n");
            unix.append("echo '").append(line).append("'\n");
        }
        windows.append("exit /b 0\r\n");
        return fakeHarness(name, windows.toString(), unix.toString());
    }

    /** 一个"一定解析得到"的命令，用于只关心分支选择的用例 */
    private static String shellCommand() {
        return isWindows() ? "cmd.exe /d /c exit 0" : "sh -c true";
    }

    /** 一个"会跑很久"的命令，用于进程树强杀用例 */
    private static List<String> longRunningCommand() {
        return isWindows()
                ? List.of("cmd.exe", "/d", "/c", "ping", "-n", "60", "127.0.0.1")
                : List.of("sh", "-c", "sleep 60");
    }

    private static boolean isWindows() {
        return System.getProperty("os.name", "").toLowerCase().contains("win");
    }

    /** 跑一条 git 命令；失败（例如机器上没有 git）返回 null */
    private static String git(Path dir, String... argv) {
        try {
            List<String> command = new ArrayList<>();
            command.add("git");
            command.addAll(List.of(argv));
            ProcessBuilder builder = new ProcessBuilder(command);
            builder.directory(dir.toFile());
            builder.redirectErrorStream(true);
            Process process = builder.start();
            String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            return process.waitFor() == 0 ? output : null;
        } catch (Exception e) {
            return null;
        }
    }

    /** 收集事件的 sink */
    private static final class Sink implements EventSink {
        private final List<String> statuses = new ArrayList<>();
        private final List<ToolEvent> tools = new ArrayList<>();
        private final List<String> deltas = new ArrayList<>();
        private final List<String> thoughts = new ArrayList<>();
        /** 每一次 {@code usage(...)} 的原始值（后一次是"最近一次调用"，不是累加） */
        private final List<Integer> usages = new ArrayList<>();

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
    }
}
