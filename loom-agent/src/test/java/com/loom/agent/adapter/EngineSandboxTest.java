package com.loom.agent.adapter;

import com.loom.agent.model.AgentDef;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 「引擎受限到什么程度」的三态测试。
 *
 * <p>被测的是线上误报本身：{@code dsh} 曾经被判成 {@code sandboxed=false}，
 * 界面照着它的命令配置显示「不受沙箱限制，运行时可访问整台机器的文件」，
 * 而它其实有文件写入沙箱（{@code [sandbox: file access denied under workspace-write mode]}），
 * 只是没有工具白名单。
 *
 * <p>两个内置命令在这里<b>照抄</b> {@code CatalogService.defaultEngines()} 的种子值：
 * 判据是"命令长什么样"，所以测试必须钉住真实的命令形状 ——
 * 以后谁改了种子，改这里的字符串时会先看到这三条用例。
 */
class EngineSandboxTest {

    /** 与种子一致：工具白名单 + 受限 settings + acceptEdits */
    private static final String CLAUDE_COMMAND =
            "claude -p --output-format stream-json --verbose "
                    + "--effort medium "
                    + "--tools \"Read,Write,Edit,Glob,Grep\" --permission-mode acceptEdits "
                    + "--strict-mcp-config --settings {settings}";

    /** 与种子一致：没有任何限制参数，但它自己的文件写入沙箱边界就是工作目录 */
    private static final String DSH_COMMAND = "dsh --profile headless {prompt}";

    @Test
    @DisplayName("★ claude-code（工具白名单 + 受限 settings）→ 受限 · 只给文件工具、不能执行命令")
    void claudeCodeIsToolsOnly() {
        EngineSandbox.Info info = sandbox(AgentDef.KIND_CLI, "claude-code", CLAUDE_COMMAND);

        assertThat(info.sandboxed()).isTrue();
        assertThat(info.note()).isEqualTo(EngineSandbox.NOTE_TOOLS_ONLY);
        assertThat(info.note()).contains("只给文件工具").contains("不能执行命令");
    }

    @Test
    @DisplayName("★ dsh（没有工具白名单，但有文件写入沙箱）→ 受限 · 只能改站点目录，但可以执行命令")
    void dshIsWorkspaceWrite() {
        EngineSandbox.Info info = sandbox(AgentDef.KIND_CLI, "dsh", DSH_COMMAND);

        // 这就是那次误报：以前这里返回 false，界面跟着报"可访问整台机器的文件"
        assertThat(info.sandboxed()).isTrue();
        assertThat(info.note()).isEqualTo(EngineSandbox.NOTE_WORKSPACE_WRITE);
        assertThat(info.note()).contains("只能改站点目录").contains("可以执行命令");
    }

    @Test
    @DisplayName("★ api-direct（kind=llm，自研工具循环）→ 受限：只有文件工具、不能执行命令")
    void apiDirectIsSelfLoopRestricted() {
        EngineSandbox.Info info = sandbox(AgentDef.KIND_LLM, "api-direct", null);

        // 以前这里是 false + null（"平台自己发 HTTP 请求，没有子进程"）。
        // 升级成工具循环之后它会真的动文件，所以要说清"能碰什么、碰不到什么"。
        assertThat(info.sandboxed())
                .as("平台自己的路径校验能保证它写不出站点目录")
                .isTrue();
        assertThat(info.note()).isEqualTo(EngineSandbox.NOTE_SELF_LOOP);
        assertThat(info.note())
                .contains("自研工具循环")
                .contains("list_files")
                .contains("read_file")
                .contains("write_file")
                .contains("不能执行命令")
                .contains("写入不出站点目录");
        // 它比 dsh 更严格：文案里绝不能出现"可以执行命令"
        assertThat(info.note()).doesNotContain("可以执行命令");
    }

    @Test
    @DisplayName("认不出来的 cli 引擎 → 未限制，但文案只说平台知道的事（不编「能访问整台机器」）")
    void unknownCliEngineIsUnrestricted() {
        EngineSandbox.Info info = sandbox(AgentDef.KIND_CLI, "my-harness",
                "/usr/local/bin/my-harness --run {prompt}");

        assertThat(info.sandboxed()).isFalse();
        assertThat(info.note()).isEqualTo(EngineSandbox.NOTE_UNRESTRICTED);
        assertThat(info.note()).contains("平台没有下发限制参数");
        assertThat(info.note()).doesNotContain("整台机器");
    }

    @Test
    @DisplayName("dsh 换了路径 / 换了引擎 id 也认得出（按可执行文件名认领）")
    void dshIsRecognizedByExecutableName() {
        EngineSandbox.Info info = sandbox(AgentDef.KIND_CLI, "someone-elses-engine",
                "\"C:\\tools\\dsh\\dsh.cmd\" --profile headless {prompt}");

        assertThat(info.sandboxed()).isTrue();
        assertThat(info.note()).isEqualTo(EngineSandbox.NOTE_WORKSPACE_WRITE);
    }

    @Test
    @DisplayName("kind 为空的老数据 → 按 llm 处理（自研 loop 的受限文案），不硬贴「未限制」")
    void missingKindFallsBackToSelfLoop() {
        AgentDef legacy = new AgentDef();
        legacy.setId("legacy");
        legacy.setName("老引擎");
        legacy.setProtocols(new ArrayList<>(List.of("OPENAI")));

        // 空 kind 由注册表按 kind='llm' 派发 → 跑的是 LlmAgentAdapter（自研 loop），
        // 于是它和 api-direct 是同一套能力边界，文案也必须一致
        assertThat(EngineSandbox.of(legacy).note()).isEqualTo(EngineSandbox.NOTE_SELF_LOOP);
        assertThat(EngineSandbox.of(legacy).sandboxed()).isTrue();
        // 真正"不涉及"只剩"连引擎定义都没有"这一种
        assertThat(EngineSandbox.of(null).note()).isNull();
        assertThat(EngineSandbox.of(null).sandboxed()).isFalse();
    }

    // ------------------------------------------------------------ 辅助

    private static EngineSandbox.Info sandbox(String kind, String id, String command) {
        AgentDef def = new AgentDef();
        def.setId(id);
        def.setName(id);
        def.setKind(kind);
        def.setCommand(command);
        def.setProtocols(new ArrayList<>(List.of("OPENAI")));
        return EngineSandbox.of(def);
    }
}
