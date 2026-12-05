package com.loom.agent.adapter;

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

/**
 * "这一轮到底改了什么"的单元测试。
 *
 * <p>两种模式都测：站点是 git 仓库时走 {@code git status --porcelain}，
 * 不是仓库时退回目录快照。<b>零改动的判定</b>是适配器最关键的判断之一 ——
 * 判断错了，用户会看到"成功"却什么都没变。
 */
class WorkspaceDiffTest {

    @TempDir
    Path tempDir;

    @Test
    @DisplayName("解析 git status --porcelain：去掉 public/ 前缀，重命名取新名字")
    void parsesPorcelain() {
        Map<String, String> entries = WorkspaceDiff.parsePorcelain("""
                 M public/index.html
                ?? public/styles.css
                R  public/old.css -> public/new.css
                """);

        assertThat(entries)
                .containsEntry("index.html", " M")
                .containsEntry("styles.css", "??")
                .containsEntry("new.css", "R ");
        // 站点根下的其它文件不算"产物改动"
        assertThat(WorkspaceDiff.parsePorcelain(" M notes.txt")).isEmpty();
    }

    @Test
    @DisplayName("差集只算本轮：跑之前就脏的文件不算这一轮写的")
    void diffIgnoresPreExistingChanges() {
        WorkspaceDiff.Snapshot before = new WorkspaceDiff.Snapshot(Map.of(
                "index.html", " M",      // 之前就改了，本轮没动
                "app.js", " M"));        // 之前就改了，本轮又改了一次（状态变了）
        WorkspaceDiff.Snapshot after = new WorkspaceDiff.Snapshot(Map.of(
                "index.html", " M",
                "app.js", "MM",
                "styles.css", "??"));    // 本轮新增

        assertThat(WorkspaceDiff.changed(before, after))
                .containsExactly("app.js", "styles.css");
    }

    @Test
    @DisplayName("删除也算改动")
    void deletionCounts() {
        WorkspaceDiff.Snapshot before = new WorkspaceDiff.Snapshot(
                Map.of("gone.html", "0:1"));
        WorkspaceDiff.Snapshot after = new WorkspaceDiff.Snapshot(Map.of());

        assertThat(WorkspaceDiff.changed(before, after)).containsExactly("gone.html");
    }

    @Test
    @DisplayName("没有 git 仓库时用目录快照：新文件能看出来")
    void fallsBackToFileSnapshot() throws IOException {
        Path siteRoot = tempDir.resolve("plain-site");
        Path publicDir = siteRoot.resolve("public");
        Files.createDirectories(publicDir);
        Files.writeString(publicDir.resolve("index.html"), "v1", StandardCharsets.UTF_8);

        WorkspaceDiff.Snapshot before = WorkspaceDiff.capture(siteRoot, publicDir, "git");

        Files.writeString(publicDir.resolve("index.html"), "v2-longer", StandardCharsets.UTF_8);
        Files.writeString(publicDir.resolve("new.css"), "body{}", StandardCharsets.UTF_8);
        // 让 mtime 一定变化（有的文件系统精度是 1 秒）
        Files.setLastModifiedTime(publicDir.resolve("index.html"),
                java.nio.file.attribute.FileTime.fromMillis(System.currentTimeMillis() + 5_000));

        WorkspaceDiff.Snapshot after = WorkspaceDiff.capture(siteRoot, publicDir, "git");
        assertThat(WorkspaceDiff.changed(before, after))
                .containsExactly("index.html", "new.css");
    }

    @Test
    @DisplayName("什么都没动 → 空列表（适配器据此报「零改动」）")
    void noChangesAtAll() {
        Path publicDir = tempDir.resolve("empty-site/public");
        WorkspaceDiff.Snapshot before = WorkspaceDiff.capture(publicDir.getParent(), publicDir, null);
        WorkspaceDiff.Snapshot after = WorkspaceDiff.capture(publicDir.getParent(), publicDir, null);

        assertThat(WorkspaceDiff.changed(before, after)).isEmpty();
    }

    @Test
    @DisplayName("git 仓库：真实跑一次 git status，新增文件被识别")
    void usesGitWhenRepositoryExists() throws Exception {
        Path siteRoot = tempDir.resolve("git-site");
        Path publicDir = siteRoot.resolve("public");
        Files.createDirectories(publicDir);
        if (!runGit(siteRoot, "git", "--version") || !runGit(siteRoot, "git", "init", "-b", "main")) {
            // 机器上没有 git：兜底路径已经被上一条用例覆盖
            return;
        }
        Files.writeString(publicDir.resolve("index.html"), "v1", StandardCharsets.UTF_8);

        WorkspaceDiff.Snapshot before = WorkspaceDiff.capture(siteRoot, publicDir, "git");
        Files.writeString(publicDir.resolve("app.js"), "console.log(1)", StandardCharsets.UTF_8);
        WorkspaceDiff.Snapshot after = WorkspaceDiff.capture(siteRoot, publicDir, "git");

        List<String> changed = WorkspaceDiff.changed(before, after);
        assertThat(changed).contains("app.js");
    }

    /** 跑一条命令；失败（例如机器上没有 git）返回 false */
    private static boolean runGit(Path dir, String... argv) {
        try {
            ProcessBuilder builder = new ProcessBuilder(List.of(argv));
            builder.directory(dir.toFile());
            builder.redirectErrorStream(true);
            Process process = builder.start();
            process.getInputStream().readAllBytes();
            return process.waitFor() == 0;
        } catch (Exception e) {
            return false;
        }
    }
}
