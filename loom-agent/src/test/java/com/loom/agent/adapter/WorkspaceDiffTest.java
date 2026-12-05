package com.loom.agent.adapter;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * "这一轮到底改了什么"的单元测试。
 *
 * <p>重点是<b>三路并集</b>（见 {@link WorkspaceDiff}）的每一路都能独立说话：
 * 文件系统快照（永远都做）、git 脏状态、<b>harness 自己提交产生的 diff</b>。
 * 最后一路是这次修复的核心 —— 不受限的 harness（{@code dsh}）会自己
 * {@code git add} + {@code git commit}，提交之后工作区是干净的，
 * 只看 {@code git status} 就会把整轮改动判成"零改动"。
 *
 * <p>真仓库用例都在<b>临时目录</b>里跑真实 git；机器上没有 git 时用
 * {@link org.junit.jupiter.api.Assumptions#assumeTrue} 跳过（不假装通过）。
 */
class WorkspaceDiffTest {

    @TempDir
    Path tempDir;

    // ------------------------------------------------------------ 纯解析 / 纯差集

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
    @DisplayName("解析 git diff --name-only：路径同样剥掉 public/（相对仓库根 → 相对 publicDir）")
    void parsesNameOnlyFromCommitDiff() {
        // git diff --name-only 输出的是相对<b>仓库根</b>的路径；快照的 key 是相对 publicDir 的。
        // 两条路必须统一，否则 publicDir.resolve(path) 会解析错。
        assertThat(WorkspaceDiff.parseNameOnly("public/index.html\npublic/styles.css\nnotes.txt\n"))
                .containsExactly("index.html", "styles.css");
    }

    @Test
    @DisplayName("差集只算本轮：跑之前就脏的文件不算这一轮写的")
    void diffIgnoresPreExistingChanges() {
        WorkspaceDiff.Snapshot before = snapshot(Map.of(),
                Map.of("index.html", " M",   // 之前就改了，本轮没动
                        "app.js", " M"));    // 之前就改了，本轮又改了一次（状态变了）
        WorkspaceDiff.Snapshot after = snapshot(Map.of(),
                Map.of("index.html", " M",
                        "app.js", "MM",
                        "styles.css", "??")); // 本轮新增

        assertThat(WorkspaceDiff.changed(before, after))
                .containsExactly("app.js", "styles.css");
    }

    @Test
    @DisplayName("删除也算改动（files 里的条目消失）")
    void deletionCounts() {
        WorkspaceDiff.Snapshot before = snapshot(Map.of("gone.html", "0:1"), Map.of());
        WorkspaceDiff.Snapshot after = snapshot(Map.of(), Map.of());

        assertThat(WorkspaceDiff.changed(before, after)).containsExactly("gone.html");
    }

    @Test
    @DisplayName("脏状态消失也算改动：harness 提交之后 status 变干净了")
    void dirtyToCleanCounts() {
        WorkspaceDiff.Snapshot before = snapshot(Map.of(), Map.of("index.html", " M"));
        WorkspaceDiff.Snapshot after = snapshot(Map.of(), Map.of());

        assertThat(WorkspaceDiff.changed(before, after)).containsExactly("index.html");
    }

    // ------------------------------------------------------------ 文件系统这一路（没有 git 也能工作）

    @Test
    @DisplayName("没有 .git 的目录：files 单独也能工作，head / dirty 为空")
    void filesSnapshotWithoutGit() throws IOException {
        Path siteRoot = tempDir.resolve("plain-site");
        Path publicDir = siteRoot.resolve("public");
        Files.createDirectories(publicDir);
        Files.writeString(publicDir.resolve("index.html"), "v1", StandardCharsets.UTF_8);

        WorkspaceDiff.Snapshot before = WorkspaceDiff.capture(siteRoot, publicDir, "git");
        assertThat(before.head()).as("没有仓库时必须容忍 head 为 null").isNull();
        assertThat(before.dirty()).isEmpty();
        assertThat(before.files()).containsKey("index.html");

        Files.writeString(publicDir.resolve("new.css"), "body{}", StandardCharsets.UTF_8);
        // 只动 mtime 也算改动（大小不变）
        Files.setLastModifiedTime(publicDir.resolve("index.html"),
                FileTime.fromMillis(System.currentTimeMillis() + 5_000));

        WorkspaceDiff.Snapshot after = WorkspaceDiff.capture(siteRoot, publicDir, "git");
        assertThat(WorkspaceDiff.detect(before, after, siteRoot, "git").paths())
                .containsExactly("index.html", "new.css");
    }

    @Test
    @DisplayName("什么都没动 → 空列表（适配器据此报「零改动」）")
    void noChangesAtAll() {
        Path publicDir = tempDir.resolve("empty-site/public");
        WorkspaceDiff.Snapshot before = WorkspaceDiff.capture(publicDir.getParent(), publicDir, null);
        WorkspaceDiff.Snapshot after = WorkspaceDiff.capture(publicDir.getParent(), publicDir, null);

        assertThat(WorkspaceDiff.detect(before, after, publicDir.getParent(), null).isEmpty()).isTrue();
    }

    // ------------------------------------------------------------ 真 git 仓库

    @Test
    @DisplayName("git 仓库 + 未提交的改动：git status 与文件快照两路都看得见")
    void usesGitWhenRepositoryExists() throws IOException {
        Path siteRoot = gitRepo("git-site");
        Path publicDir = siteRoot.resolve("public");
        Files.writeString(publicDir.resolve("index.html"), "v1", StandardCharsets.UTF_8);
        assertThat(commitAll(siteRoot, "init")).isTrue();

        WorkspaceDiff.Snapshot before = WorkspaceDiff.capture(siteRoot, publicDir, "git");
        assertThat(before.head()).as("有提交时 head 必须拿到").isNotBlank();
        assertThat(before.dirty()).isEmpty();

        Files.writeString(publicDir.resolve("app.js"), "console.log(1)", StandardCharsets.UTF_8);

        WorkspaceDiff.Snapshot after = WorkspaceDiff.capture(siteRoot, publicDir, "git");
        assertThat(after.dirty()).containsEntry("app.js", "??");
        assertThat(WorkspaceDiff.changed(before, after)).contains("app.js");
    }

    @Test
    @DisplayName("★ harness 自己 git add + git commit：工作区是干净的，改动仍必须被检出")
    void detectsCommitMadeByHarnessItself() throws IOException {
        // 这次修复的核心用例。dsh 这类不受限 harness 的收尾动作就是 add + commit：
        //   git status --porcelain  →  空
        // 旧实现据此判"零改动"，用户看到的却是"跑了很久 + 一长串工作总结"。
        Path siteRoot = gitRepo("commit-site");
        Path publicDir = siteRoot.resolve("public");
        Files.writeString(publicDir.resolve("index.html"), "<h1>v1</h1>", StandardCharsets.UTF_8);
        assertThat(commitAll(siteRoot, "init")).isTrue();

        WorkspaceDiff.Snapshot before = WorkspaceDiff.capture(siteRoot, publicDir, "git");
        assertThat(before.head()).isNotBlank();

        // harness 干了活，然后自己提交
        Files.writeString(publicDir.resolve("index.html"), "<h1>v2</h1>", StandardCharsets.UTF_8);
        Files.writeString(publicDir.resolve("styles.css"), "body{margin:0}", StandardCharsets.UTF_8);
        Files.writeString(publicDir.resolve("app.js"), "console.log(2)", StandardCharsets.UTF_8);
        assertThat(commitAll(siteRoot, "harness: rewrite")).isTrue();

        WorkspaceDiff.Snapshot after = WorkspaceDiff.capture(siteRoot, publicDir, "git");
        // 旧实现的误判现场：提交之后工作区一干二净
        assertThat(after.dirty()).as("harness 提交之后 git status 是空的").isEmpty();
        assertThat(after.head()).as("HEAD 必须变了").isNotEqualTo(before.head());

        WorkspaceDiff.Change change = WorkspaceDiff.detect(before, after, siteRoot, "git");
        assertThat(change.paths()).containsExactly("app.js", "index.html", "styles.css");
        // 新提交那一路确实贡献了这三个文件
        assertThat(change.fromCommit()).containsExactly("app.js", "index.html", "styles.css");
        // 改动只来自新提交 → 适配器会用"harness 自己提交了 git"的文案
        assertThat(change.onlyFromCommit()).isTrue();

        // 路径是相对 publicDir 的：适配器要能 publicDir.resolve(path)
        assertThat(change.paths()).allMatch(path -> !path.startsWith("public/"));
        for (String path : change.paths()) {
            assertThat(Files.exists(publicDir.resolve(path)))
                    .as("changed 里的路径必须能直接相对 publicDir 解析: %s", path)
                    .isTrue();
            assertThat(WorkspaceDiff.exists(publicDir, path)).isTrue();
        }
    }

    @Test
    @DisplayName("回归：harness 改了文件但没提交，照样能检出")
    void detectsEditWithoutCommit() throws IOException {
        Path siteRoot = gitRepo("edit-site");
        Path publicDir = siteRoot.resolve("public");
        Files.writeString(publicDir.resolve("index.html"), "v1", StandardCharsets.UTF_8);
        assertThat(commitAll(siteRoot, "init")).isTrue();

        WorkspaceDiff.Snapshot before = WorkspaceDiff.capture(siteRoot, publicDir, "git");

        Files.writeString(publicDir.resolve("index.html"), "v2 changed", StandardCharsets.UTF_8);
        Files.writeString(publicDir.resolve("app.js"), "console.log(1)", StandardCharsets.UTF_8);

        WorkspaceDiff.Snapshot after = WorkspaceDiff.capture(siteRoot, publicDir, "git");
        assertThat(after.head()).as("没提交，HEAD 不变").isEqualTo(before.head());
        assertThat(after.dirty()).containsEntry("index.html", " M").containsEntry("app.js", "??");

        assertThat(WorkspaceDiff.changed(before, after)).containsExactly("app.js", "index.html");
        assertThat(WorkspaceDiff.detect(before, after, siteRoot, "git").paths())
                .containsExactly("app.js", "index.html");
    }

    @Test
    @DisplayName("改了又改回原样（内容、大小都一样）：dirty 干净，靠 mtime 也算改动 —— 所以三路要取并集")
    void rewriteSameContentNewerMtimeCounts() throws IOException {
        Path siteRoot = gitRepo("rewrite-site");
        Path publicDir = siteRoot.resolve("public");
        Path index = publicDir.resolve("index.html");
        Files.writeString(index, "v1", StandardCharsets.UTF_8);
        assertThat(commitAll(siteRoot, "init")).isTrue();

        WorkspaceDiff.Snapshot before = WorkspaceDiff.capture(siteRoot, publicDir, "git");

        // "改了一版又改回去"：终态与 HEAD 一模一样，git 什么也看不出来
        Files.writeString(index, "v2", StandardCharsets.UTF_8);
        Files.writeString(index, "v1", StandardCharsets.UTF_8);
        Files.setLastModifiedTime(index, FileTime.fromMillis(System.currentTimeMillis() + 5_000));

        WorkspaceDiff.Snapshot after = WorkspaceDiff.capture(siteRoot, publicDir, "git");
        assertThat(after.dirty()).as("内容与 HEAD 相同，git 认为干净").isEmpty();
        assertThat(after.head()).isEqualTo(before.head());
        assertThat(after.files().get("index.html")).isNotEqualTo(before.files().get("index.html"));

        assertThat(WorkspaceDiff.changed(before, after)).containsExactly("index.html");
        assertThat(WorkspaceDiff.detect(before, after, siteRoot, "git").paths())
                .containsExactly("index.html");
    }

    @Test
    @DisplayName("删除也能检出：未提交的删除靠状态/快照，提交掉的删除靠新提交 diff")
    void detectsDeletion() throws IOException {
        Path siteRoot = gitRepo("delete-site");
        Path publicDir = siteRoot.resolve("public");
        Files.writeString(publicDir.resolve("index.html"), "v1", StandardCharsets.UTF_8);
        Files.writeString(publicDir.resolve("old.css"), "body{}", StandardCharsets.UTF_8);
        assertThat(commitAll(siteRoot, "init")).isTrue();

        WorkspaceDiff.Snapshot before = WorkspaceDiff.capture(siteRoot, publicDir, "git");

        // ① 只删不提交
        Files.delete(publicDir.resolve("old.css"));
        WorkspaceDiff.Snapshot afterUncommitted = WorkspaceDiff.capture(siteRoot, publicDir, "git");
        WorkspaceDiff.Change uncommitted =
                WorkspaceDiff.detect(before, afterUncommitted, siteRoot, "git");
        assertThat(uncommitted.paths()).containsExactly("old.css");
        assertThat(uncommitted.fromCommit()).as("没提交，提交那一路没东西").isEmpty();
        assertThat(WorkspaceDiff.exists(publicDir, "old.css")).isFalse();

        // ② 再删一个并且提交（工作区又被清干净）
        Files.delete(publicDir.resolve("index.html"));
        assertThat(commitAll(siteRoot, "harness: drop index")).isTrue();
        WorkspaceDiff.Snapshot afterCommitted = WorkspaceDiff.capture(siteRoot, publicDir, "git");
        assertThat(afterCommitted.dirty()).isEmpty();
        assertThat(afterCommitted.head()).isNotEqualTo(before.head());

        WorkspaceDiff.Change committed = WorkspaceDiff.detect(before, afterCommitted, siteRoot, "git");
        assertThat(committed.paths()).containsExactly("index.html", "old.css");
        assertThat(committed.fromCommit()).containsExactly("index.html", "old.css");
    }

    @Test
    @DisplayName("新提交的 diff 跑不通：忽略这一路（打 WARN），不把整轮判定弄失败")
    void commitDiffFailureIsIgnored() throws IOException {
        Path siteRoot = gitRepo("bad-commit-site");
        Path publicDir = siteRoot.resolve("public");
        Files.writeString(publicDir.resolve("index.html"), "v1", StandardCharsets.UTF_8);
        assertThat(commitAll(siteRoot, "init")).isTrue();

        WorkspaceDiff.Snapshot before = WorkspaceDiff.capture(siteRoot, publicDir, "git");
        Files.writeString(publicDir.resolve("app.js"), "console.log(1)", StandardCharsets.UTF_8);
        WorkspaceDiff.Snapshot after = WorkspaceDiff.capture(siteRoot, publicDir, "git");

        // 伪造一个对不上的 head：git diff 必然失败
        WorkspaceDiff.Snapshot broken = new WorkspaceDiff.Snapshot(
                before.files(), before.dirty(), "0000000000000000000000000000000000000000");
        WorkspaceDiff.Change change = WorkspaceDiff.detect(broken, after, siteRoot, "git");

        assertThat(change.fromCommit()).isEmpty();
        assertThat(change.paths()).as("另外两路还在，照样检出 app.js").containsExactly("app.js");
    }

    // ------------------------------------------------------------ 辅助

    private static WorkspaceDiff.Snapshot snapshot(Map<String, String> files, Map<String, String> dirty) {
        return new WorkspaceDiff.Snapshot(files, dirty, null);
    }

    /** 建一个带 {@code public/} 的真仓库；机器上没有 git 就跳过这条用例 */
    private Path gitRepo(String name) throws IOException {
        Path siteRoot = tempDir.resolve(name);
        Files.createDirectories(siteRoot.resolve("public"));
        assumeTrue(git(siteRoot, "--version") != null, "机器上没有 git，跳过真仓库用例");
        assertThat(git(siteRoot, "init", "-b", "main")).isNotNull();
        git(siteRoot, "config", "user.name", "Loom Test");
        git(siteRoot, "config", "user.email", "loom@test.local");
        // 行尾转换会让"改了又改回原样"的用例不稳
        git(siteRoot, "config", "core.autocrlf", "false");
        git(siteRoot, "config", "commit.gpgsign", "false");
        return siteRoot;
    }

    /** harness 那边就是这么干的：{@code add -A} + {@code commit} */
    private static boolean commitAll(Path siteRoot, String message) {
        return git(siteRoot, "add", "-A") != null
                && git(siteRoot, "commit", "-m", message, "--quiet") != null;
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
}
