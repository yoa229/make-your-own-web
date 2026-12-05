package com.loom.agent.adapter;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * 命令装配的单元测试 —— 不碰数据库、不碰 Spring。
 *
 * <p>这里钉的是"命令<b>怎么被拆、怎么被解析</b>"，因为这一层的错误会直接变成
 * 命令注入面或者"明明装了却报没装"。
 */
class HarnessCommandTest {

    @TempDir
    Path tempDir;

    @Test
    @DisplayName("按空白切分，双引号里的空格保留")
    void tokenizeKeepsQuotedSpaces() {
        assertThat(HarnessCommand.tokenize("claude -p --output-format stream-json"))
                .containsExactly("claude", "-p", "--output-format", "stream-json");
        assertThat(HarnessCommand.tokenize("\"C:\\Program Files\\node\\dsh.cmd\" --profile headless"))
                .containsExactly("C:\\Program Files\\node\\dsh.cmd", "--profile", "headless");
        assertThat(HarnessCommand.tokenize("   ")).isEmpty();
        assertThat(HarnessCommand.tokenize(null)).isEmpty();
    }

    @Test
    @DisplayName("解析不到的命令 = 未安装；PATH 上的命令解析得到")
    void resolvesFromPath() {
        assertThat(HarnessCommand.available("loom-绝对不存在的-harness-xyz")).isFalse();
        assertThat(HarnessCommand.executableToken("loom-绝对不存在的-harness-xyz")).isNull();
        assertThat(HarnessCommand.available("")).isFalse();
        assertThat(HarnessCommand.available(null)).isFalse();

        // 一个一定在 PATH 上的程序（测试自己跑在它的宿主系统里）
        String shell = isWindows() ? "cmd.exe" : "sh";
        assertThat(HarnessCommand.available(shell + " /c echo hi")).isTrue();
        assertThat(HarnessCommand.executableToken(shell)).isNotNull();
    }

    @Test
    @DisplayName("shell 元字符一律拒绝：命令不是拼给 shell 的")
    void rejectsShellMetacharacters() {
        assertThat(HarnessCommand.validate("dsh --profile headless")).isEmpty();
        assertThat(HarnessCommand.validate("dsh && rm -rf /")).isPresent();
        assertThat(HarnessCommand.validate("dsh | cat")).isPresent();
        assertThat(HarnessCommand.validate("dsh; whoami")).isPresent();
        assertThat(HarnessCommand.validate("")).isPresent();
        assertThat(HarnessCommand.validate(null)).isPresent();
    }

    @Test
    @DisplayName("★ {prompt} 只能用在可直接执行的程序上：.cmd 里用会被拒绝（否则用户输入会进 cmd.exe）")
    void promptPlaceholderIsRejectedForCmdShims() {
        assumeTrue(isWindows(), "Windows 才有 .cmd 包装");
        assertThat(HarnessCommand.supportsPromptArgument("cmd.exe /c echo {prompt}")).isFalse();
        assertThat(HarnessCommand.validate("cmd.exe /c echo {prompt}")).isPresent();
    }

    @Test
    @DisplayName("★ 提示词作为【单个 argv】：多行 / 空格 / 引号都原样进 args，不被拆开")
    void promptIsOneArgvElement() {
        String javaExe = Path.of(System.getProperty("java.home"), "bin",
                isWindows() ? "java.exe" : "java").toString();
        String prompt = "第一行 & 顺便\n第二行 \"带引号\" 的 %PATH% 提示词";

        ProcessBuilder builder = HarnessCommand.processBuilder(
                "\"" + javaExe + "\" -version {prompt}", prompt, null, tempDir);

        List<String> argv = builder.command();
        // 整个提示词就是<b>一个</b>元素，没有被空白切开，也没有经过任何 shell
        assertThat(argv).contains(prompt);
        assertThat(argv.get(argv.size() - 1)).isEqualTo(prompt);
        assertThat(argv).noneMatch(arg -> arg.endsWith("顺便"));
    }

    @Test
    @DisplayName("★ npm 的 .cmd 外壳（dsh 就是）能解析出 node + bin.js，提示词直接交给 node，不再经过 cmd.exe")
    void unwrapsNpmShimAndSkipsCmdExe() throws Exception {
        assumeTrue(isWindows(), "npm 的 .cmd 外壳只存在于 Windows");
        Path dir = tempDir.resolve("node_global");
        Path moduleDir = dir.resolve("node_modules").resolve("@deepseek-ai").resolve("dsh");
        Files.createDirectories(moduleDir.resolve("lib"));
        Path binJs = moduleDir.resolve("lib").resolve("bin.js");
        Files.writeString(binJs, "// 真的 dsh 入口\n");
        Path node = dir.resolve("node.exe");
        Files.writeString(node, "MZ-fake-node");

        Path shim = dir.resolve("dsh.cmd");
        Files.writeString(shim, """
                @ECHO off
                GOTO start
                :start
                IF EXIST "%dp0%\\node.exe" (
                  SET "_prog=%dp0%\\node.exe"
                ) ELSE (
                  SET "_prog=node"
                )
                "%_prog%"  "%dp0%\\node_modules\\@deepseek-ai\\dsh\\lib\\bin.js" %*
                """);

        // 解析得出真实目标
        assertThat(HarnessCommand.unwrapShim(shim)).contains(List.of(node.toString(), binJs.toString()));
        assertThat(HarnessCommand.supportsPromptArgument("\"" + shim + "\" --profile headless {prompt}"))
                .isTrue();
        assertThat(HarnessCommand.validate("\"" + shim + "\" --profile headless {prompt}")).isEmpty();

        String prompt = "把标题改大\n顺便 & 加一句 %USERPROFILE% 的 \"引用\"";
        ProcessBuilder builder = HarnessCommand.processBuilder(
                "\"" + shim + "\" --profile headless {prompt}", prompt, null, tempDir);

        List<String> argv = builder.command();
        assertThat(argv.get(0)).isEqualTo(node.toString());
        assertThat(argv.get(1)).isEqualTo(binJs.toString());
        assertThat(argv).containsSubsequence("--profile", "headless", prompt);
        // 关键：整条命令行里没有 cmd.exe，用户提示词到不了任何 shell
        assertThat(argv).noneMatch(arg -> arg.toLowerCase().contains("cmd.exe"));
    }

    @Test
    @DisplayName("★ 不是 npm 外壳的 .cmd 用 {prompt} → 保存时就拒绝（绕过不了就别开这个口子）")
    void rejectsPromptForPlainCmdShim() throws Exception {
        assumeTrue(isWindows(), "只有 Windows 才会包 cmd.exe");
        Path shim = tempDir.resolve("my-tool.cmd");
        Files.writeString(shim, "@echo off\r\necho hello\r\n");
        assertThat(HarnessCommand.unwrapShim(shim)).isEmpty();

        String command = "\"" + shim + "\" --task {prompt}";
        assertThat(HarnessCommand.supportsPromptArgument(command)).isFalse();
        assertThat(HarnessCommand.validate(command)).isPresent();
        assertThatThrownBy(() -> HarnessCommand.processBuilder(command, "hi", null, tempDir))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining(".cmd");
    }

    @Test
    @DisplayName("★ {settings} 换成平台生成的临时文件路径（单个 argv），JSON 本身绝不进命令行")
    void substitutesSettingsPath() throws Exception {
        String javaExe = Path.of(System.getProperty("java.home"), "bin",
                isWindows() ? "java.exe" : "java").toString();
        Path settings = tempDir.resolve("harness-settings.json");
        Files.writeString(settings, HarnessSandbox.settingsJson());

        ProcessBuilder builder = HarnessCommand.processBuilder(
                "\"" + javaExe + "\" -version --settings {settings}", "提示词", settings, tempDir);

        List<String> argv = builder.command();
        assertThat(argv).contains("--settings", settings.toString());
        assertThat(String.join(" ", argv)).doesNotContain("permissions");

        // 没生成文件却写了 {settings}：明确报错，不要跑一个没有沙箱的 harness
        assertThatThrownBy(() -> HarnessCommand.processBuilder(
                "\"" + javaExe + "\" -version --settings {settings}", "提示词", null, tempDir))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("{settings}");
    }

    @Test
    @DisplayName("收紧后的 claude 命令能通过保存校验，且提示词走 stdin（不带 {prompt}）")
    void hardenedClaudeCommandValidates() {
        String command = "claude -p --output-format stream-json --verbose "
                + "--tools \"Read,Write,Edit,Glob,Grep\" --permission-mode dontAsk "
                + "--strict-mcp-config --settings {settings}";
        assertThat(HarnessCommand.validate(command)).isEmpty();
        assertThat(HarnessCommand.tokenize(command))
                .contains("Read,Write,Edit,Glob,Grep", "dontAsk", "--strict-mcp-config",
                        HarnessCommand.SETTINGS_PLACEHOLDER)
                .doesNotContain(HarnessCommand.PROMPT_PLACEHOLDER);
    }

    @Test
    @DisplayName(".cmd / .bat 在 Windows 上要经 cmd.exe，其它平台/真实 exe 直接启动")
    void cmdWrapperDecision() throws Exception {
        Method needs = HarnessCommand.class.getDeclaredMethod("needsCmdWrapper", java.nio.file.Path.class);
        needs.setAccessible(true);
        assertThat(needs.invoke(null, java.nio.file.Path.of("C:\\x\\dsh.cmd")))
                .isEqualTo(isWindows());
        assertThat(needs.invoke(null, java.nio.file.Path.of("C:\\x\\claude.bat")))
                .isEqualTo(isWindows());
        assertThat(needs.invoke(null, java.nio.file.Path.of("C:\\x\\node.exe"))).isEqualTo(false);
    }

    @Test
    @DisplayName("★ Windows：优先 .cmd / .exe，别拿 npm 那个无扩展名的 Git-Bash shim")
    void prefersWindowsExecutableExtensions() throws Exception {
        assumeTrue(isWindows(), "只有 Windows 上的 PATH 会同时出现 x.cmd 与无扩展名的 x");
        Path dir = tempDir;
        Files.writeString(dir.resolve("loom-fake-harness"), "#!/bin/sh\nexit 0\n");
        Files.writeString(dir.resolve("loom-fake-harness.cmd"), "@echo off\r\nexit /b 0\r\n");

        Method probe = HarnessCommand.class.getDeclaredMethod(
                "probe", java.nio.file.Path.class, String.class, boolean.class);
        probe.setAccessible(true);
        Path hit = (Path) probe.invoke(null, dir, "loom-fake-harness", true);

        assertThat(hit.getFileName().toString()).isEqualTo("loom-fake-harness.cmd");
    }

    @Test
    @DisplayName("没有 {prompt} 时不往命令行塞提示词：提示词只走 stdin")
    void promptStaysOutOfArgvWithoutPlaceholder() {
        // 用当前 JVM 的绝对路径当"一个一定存在的可执行文件"，避免依赖 PATH
        String javaExe = java.nio.file.Path.of(System.getProperty("java.home"), "bin",
                isWindows() ? "java.exe" : "java").toString();
        ProcessBuilder builder = HarnessCommand.processBuilder(
                "\"" + javaExe + "\" -version", "含 & | ; 的用户提示词", java.nio.file.Path.of(".").toAbsolutePath());
        List<String> argv = builder.command();
        assertThat(argv).doesNotContain("含 & | ; 的用户提示词");
        assertThat(argv).noneMatch(arg -> arg.contains("用户提示词"));
        // 合并 stderr 到 stdout：失败时用户才能看到 harness 的报错原文
        assertThat(builder.redirectErrorStream()).isTrue();
        Map<String, String> env = builder.environment();
        assertThat(env).containsEntry("NO_COLOR", "1");
    }

    private static boolean isWindows() {
        return System.getProperty("os.name", "").toLowerCase().contains("win");
    }
}
