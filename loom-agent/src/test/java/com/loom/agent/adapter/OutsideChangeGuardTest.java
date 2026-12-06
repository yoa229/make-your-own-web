package com.loom.agent.adapter;

import com.loom.agent.service.RunRegistry;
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
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 站外改动检测（最后一道防线）的单元测试。
 *
 * <p>这里<b>不碰 Loom 真实的项目根</b>：把被监视的根换成 {@link TempDir}，
 * 免得跑一次测试就把开发目录里别人正在改的文件当成"harness 越界"。
 *
 * <p>两半各测一遍：<b>产品源码</b>（{@link OutsideChangeGuard#snapshot()}，判错会让运行失败）
 * 和<b>兄弟站点的工作区</b>（{@link OutsideChangeGuard#otherSitesSnapshot}，只报警），
 * 后者包括三条排除规则：当前站点、正在运行的站点、中途才开始跑的站点。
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

    // ------------------------------------------------------------ 跨站点（第二个盲区）

    @Test
    @DisplayName("★ 别的站点的工作区被改 → 跨站点差集能指到「哪个站点的哪个文件」")
    void detectsOtherSiteChange() throws IOException {
        site("site_other", "index.html", "v1");
        site("site_mine", "index.html", "mine");

        OutsideChangeGuard.OtherSites before = guard.otherSitesSnapshot(dataDir(), "site_mine", Set.of());
        Files.writeString(dataDir().resolve("workspaces/site_other/public/index.html"), "tampered-by-harness");
        OutsideChangeGuard.OtherSites after = guard.otherSitesSnapshot(
                dataDir(), "site_mine", before.excludedSiteIds());

        Map<String, List<String>> touched = guard.otherSitesChanged(before, after);
        assertThat(touched).containsOnlyKeys("site_other");
        assertThat(touched.get("site_other")).containsExactly("public/index.html");
        // 文案要能让用户一眼看出是哪个站点
        assertThat(OutsideChangeGuard.describeSites(touched))
                .contains("site_other")
                .contains("public/index.html");
    }

    @Test
    @DisplayName("当前站点自己动不算跨站点：那是这一轮正常的产物")
    void ignoresCurrentSite() throws IOException {
        site("site_mine", "index.html", "v1");
        Path mine = dataDir().resolve("workspaces/site_mine/public/index.html");

        OutsideChangeGuard.OtherSites before = guard.otherSitesSnapshot(dataDir(), "site_mine", Set.of());
        Files.writeString(mine, "改过了，而且比刚才长");
        OutsideChangeGuard.OtherSites after = guard.otherSitesSnapshot(
                dataDir(), "site_mine", before.excludedSiteIds());

        assertThat(guard.otherSitesChanged(before, after)).isEmpty();
    }

    @Test
    @DisplayName("★ 正在运行的站点被排除：不同站点可以同时跑，它们本来就在合法地写自己的目录")
    void excludesRunningSite() throws IOException {
        RunRegistry registry = new RunRegistry();
        OutsideChangeGuard guardWithLeases =
                new OutsideChangeGuard(settings, properties, tempDir, registry);
        site("site_running", "index.html", "v1");
        site("site_idle", "index.html", "v1");
        // site_running 此刻正在跑（持有站点锁）
        registry.register("ses_1");
        registry.acquireSite("site_running", "ses_1");

        OutsideChangeGuard.OtherSites before =
                guardWithLeases.otherSitesSnapshot(dataDir(), "site_other", Set.of());
        assertThat(before.entries().keySet())
                .as("运行中的站点不进快照")
                .noneMatch(key -> key.startsWith("site_running/"))
                .anyMatch(key -> key.startsWith("site_idle/"));

        Files.writeString(dataDir().resolve("workspaces/site_running/public/index.html"), "它自己这一轮的产物");
        OutsideChangeGuard.OtherSites after = guardWithLeases.otherSitesSnapshot(
                dataDir(), "site_other", before.excludedSiteIds());

        assertThat(guardWithLeases.otherSitesChanged(before, after))
                .as("运行中的站点被改了也不算跨站点告警")
                .isEmpty();
    }

    @Test
    @DisplayName("★ 中途才开始跑的站点整轮都不算：否则「文件凭空消失」会变成一次误报")
    void siteStartingMidRunIsIgnored() throws IOException {
        RunRegistry registry = new RunRegistry();
        OutsideChangeGuard guardWithLeases =
                new OutsideChangeGuard(settings, properties, tempDir, registry);
        site("site_late", "index.html", "v1");

        OutsideChangeGuard.OtherSites before =
                guardWithLeases.otherSitesSnapshot(dataDir(), "site_mine", Set.of());
        assertThat(before.entries().keySet()).anyMatch(key -> key.startsWith("site_late/"));

        // 这一轮中途它开始跑了（快照之后才拿到站点锁）
        registry.register("ses_1");
        registry.acquireSite("site_late", "ses_1");
        Files.writeString(dataDir().resolve("workspaces/site_late/public/index.html"), "它自己开始写了");

        OutsideChangeGuard.OtherSites after = guardWithLeases.otherSitesSnapshot(
                dataDir(), "site_mine", before.excludedSiteIds());
        assertThat(guardWithLeases.otherSitesChanged(before, after)).isEmpty();
    }

    @Test
    @DisplayName("没有别的站点 / workspaces 目录不存在 → 空快照，不报错")
    void noOtherSitesIsNotAnError() throws IOException {
        // ① workspaces 整个不存在（新装的数据目录、或者测试用的临时目录）
        OutsideChangeGuard.OtherSites missing = guard.otherSitesSnapshot(dataDir(), "site_mine", Set.of());
        assertThat(missing.isEmpty()).isTrue();
        assertThat(guard.otherSitesChanged(missing, missing)).isEmpty();

        // ② 有 workspaces，但里面只有当前站点
        site("site_mine", "index.html", "v1");
        OutsideChangeGuard.OtherSites onlyMine = guard.otherSitesSnapshot(dataDir(), "site_mine", Set.of());
        assertThat(onlyMine.isEmpty()).isTrue();
        assertThat(guard.otherSitesChanged(onlyMine, onlyMine)).isEmpty();

        // ③ 连数据目录都是 null（没配 loom.data-dir）—— 什么都不查，也不抛
        OutsideChangeGuard.OtherSites noData = guard.otherSitesSnapshot(null, "site_mine", Set.of());
        assertThat(noData.isEmpty()).isTrue();
        assertThat(guard.otherSitesChanged(null, null)).isEmpty();
    }

    @Test
    @DisplayName("删掉一个别的站点的文件同样算「被动过」")
    void detectsDeletionInOtherSite() throws IOException {
        site("site_other", "about.html", "v1");

        OutsideChangeGuard.OtherSites before = guard.otherSitesSnapshot(dataDir(), "site_mine", Set.of());
        Files.delete(dataDir().resolve("workspaces/site_other/public/about.html"));
        OutsideChangeGuard.OtherSites after = guard.otherSitesSnapshot(
                dataDir(), "site_mine", before.excludedSiteIds());

        assertThat(guard.otherSitesChanged(before, after))
                .containsKey("site_other");
    }

    // ------------------------------------------------------------ 辅助

    /** 造一个站点工作区：{@code {tempDir}/workspaces/{siteId}/public/{file}} */
    private void site(String siteId, String file, String content) throws IOException {
        Path publicDir = dataDir().resolve("workspaces").resolve(siteId).resolve("public");
        Files.createDirectories(publicDir);
        Files.writeString(publicDir.resolve(file), content);
    }

    /** 数据根（测试里就是临时目录；与 {@code properties.dataDir()} 一致） */
    private Path dataDir() {
        return tempDir.resolve("data");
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
