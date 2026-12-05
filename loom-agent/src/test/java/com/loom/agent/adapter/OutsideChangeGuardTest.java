package com.loom.agent.adapter;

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
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 站外改动检测（最后一道防线）的单元测试。
 *
 * <p>这里<b>不碰 Loom 真实的项目根</b>：把被监视的根换成 {@link TempDir}，
 * 免得跑一次测试就把开发目录里别人正在改的文件当成"harness 越界"。
 */
class OutsideChangeGuardTest {

    @TempDir
    Path tempDir;

    private SettingsService settings;
    private LoomProperties properties;
    private OutsideChangeGuard guard;

    @BeforeEach
    void setUp() {
        settings = mock(SettingsService.class);
        when(settings.booleanValue(AppSetting.HARNESS_OUTSIDE_CHECK)).thenReturn(true);
        properties = new LoomProperties(tempDir.toString(), null, "git");
        guard = new OutsideChangeGuard(settings, properties, tempDir);
    }

    @Test
    @DisplayName("★ git 仓库里动了文件 → 前后快照差集能指出来")
    void detectsChangedFile() throws IOException {
        assumeTrue(gitAvailable(), "这台机器上没有 git，跳过 git 路径");
        initRepo();

        OutsideChangeGuard.Snapshot before = guard.snapshot();
        Files.writeString(tempDir.resolve("README.md"), "被改过了");
        Files.writeString(tempDir.resolve("新文件.txt"), "新增");
        OutsideChangeGuard.Snapshot after = guard.snapshot();

        assertThat(guard.changed(before, after))
                .contains("README.md", "新文件.txt");
    }

    @Test
    @DisplayName("没动过就是空的：两次快照的差集不能自己吓自己")
    void noChangeMeansEmpty() throws IOException {
        assumeTrue(gitAvailable(), "这台机器上没有 git，跳过 git 路径");
        initRepo();
        Files.writeString(tempDir.resolve("a.txt"), "1");

        OutsideChangeGuard.Snapshot before = guard.snapshot();
        OutsideChangeGuard.Snapshot after = guard.snapshot();
        assertThat(guard.changed(before, after)).isEmpty();
    }

    @Test
    @DisplayName("★ 开关关掉之后一片空白：snapshot() 返回 null，差集恒为空（开发时不被自己绊到）")
    void disabledMeansNoWork() throws IOException {
        when(settings.booleanValue(AppSetting.HARNESS_OUTSIDE_CHECK)).thenReturn(false);
        Files.writeString(tempDir.resolve("x.txt"), "1");

        assertThat(guard.snapshot()).isNull();
        assertThat(guard.changed(null, null)).isEmpty();
        assertThat(guard.enabled()).isFalse();
    }

    @Test
    @DisplayName("没有 git 时退回文件树快照：docs 下的改动同样能被发现")
    void fallsBackToFileTree() throws IOException {
        Path docs = tempDir.resolve("docs");
        Files.createDirectories(docs);
        Path page = docs.resolve("page.md");
        Files.writeString(page, "v1");

        OutsideChangeGuard.Snapshot before = guard.snapshot();
        assertThat(before).isNotNull();
        // mtime 的精度有限，显式拉开一次
        Files.writeString(page, "v2-longer");
        Files.setLastModifiedTime(page, java.nio.file.attribute.FileTime.fromMillis(
                System.currentTimeMillis() + 5_000));
        OutsideChangeGuard.Snapshot after = guard.snapshot();

        assertThat(guard.changed(before, after)).containsExactly("docs/page.md");
    }

    @Test
    @DisplayName("git 输出解析：新增 / 修改 / 删除 / 重命名都算路径")
    void parsesPorcelain() {
        Map<String, String> entries = OutsideChangeGuard.parsePorcelain("""
                 M frontend/src/app.ts
                ?? loom-agent/src/New.java
                 D docs/old.md
                R  docs/a.md -> docs/b.md
                """);
        assertThat(entries).containsEntry("frontend/src/app.ts", " M")
                .containsEntry("loom-agent/src/New.java", "??")
                .containsEntry("docs/old.md", " D")
                .containsEntry("docs/b.md", "R ");
    }

    @Test
    @DisplayName("报错消息里最多列 10 条，多的折算成「等 N 个文件」")
    void describeTruncates() {
        assertThat(OutsideChangeGuard.describe(List.of())).isEqualTo("（无）");
        assertThat(OutsideChangeGuard.describe(List.of("a.md", "b.md"))).isEqualTo("a.md、b.md");

        String many = OutsideChangeGuard.describe(
                List.of("1", "2", "3", "4", "5", "6", "7", "8", "9", "10", "11", "12"));
        assertThat(many).contains("等 12 个文件").doesNotContain("11");
    }

    // ------------------------------------------------------------ 辅助

    private boolean gitAvailable() {
        return HarnessCommand.available("git");
    }

    private void initRepo() throws IOException {
        if (!Files.isDirectory(tempDir.resolve(".git"))) {
            ProcessBuilder builder = new ProcessBuilder("git", "init", "-q");
            builder.directory(tempDir.toFile());
            builder.redirectErrorStream(true);
            try {
                Process process = builder.start();
                process.getInputStream().readAllBytes();
                process.waitFor();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        // 一个已跟踪的文件：reset 掉未跟踪状态，让改动以 " M" 的形式出现
        Files.writeString(tempDir.resolve("README.md"), "原样", StandardCharsets.UTF_8);
        for (String[] cmd : new String[][]{{"git", "add", "-A"},
                {"git", "-c", "user.email=loom@local", "-c", "user.name=loom", "commit", "-qm", "init"}}) {
            ProcessBuilder builder = new ProcessBuilder(cmd);
            builder.directory(tempDir.toFile());
            builder.redirectErrorStream(true);
            try {
                Process process = builder.start();
                process.getInputStream().readAllBytes();
                process.waitFor();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
    }
}
