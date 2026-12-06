package com.loom.deploy.service;

import com.loom.common.api.BizException;
import com.loom.common.api.ErrorCode;
import com.loom.common.config.LoomProperties;
import com.loom.common.settings.AppSetting;
import com.loom.common.settings.SettingsService;
import com.loom.common.util.FileOps;
import com.loom.common.workspace.WorkspaceStore;
import com.loom.deploy.DeployTestApplication;
import com.loom.deploy.model.DeployStatus;
import com.loom.deploy.model.Deployment;
import com.loom.deploy.model.SiteDeploymentSummary;
import com.loom.deploy.repository.DeploymentMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.transaction.annotation.Transactional;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 部署服务的集成测试。
 *
 * <p>产物目录仍然用 {@code @TempDir}（文件系统是业务的一部分，不该写进项目目录）；
 * 部署记录走真实 MySQL（{@code loom_test}），所以 {@link DeploymentMapper} 从上下文注入，
 * {@link DeployService} 用手工装配 —— 它需要一个指向临时目录的 {@link WorkspaceStore}。
 *
 * <p>{@code @Transactional} 让每个用例结束时回滚，{@code deployments} 表不留数据。
 */
@SpringBootTest(classes = DeployTestApplication.class)
@Transactional
class DeployServiceTest {

    private static final String SITE = "site_1";
    private static final String SLUG = "my-site";

    @TempDir
    Path dataDir;

    @Autowired
    private DeploymentMapper deploymentMapper;

    /** 可调业务参数（发布上限等）来自真实设置表 */
    @Autowired
    private SettingsService settings;

    private WorkspaceStore workspace;
    private DeployService deploy;

    @BeforeEach
    void setUp() {
        LoomProperties props = new LoomProperties(dataDir.toString(), null, "git");
        workspace = new WorkspaceStore(props);
        deploy = new DeployService(workspace, deploymentMapper, new ArtifactVerifier(), settings);
    }

    private void writeSite(String html) throws IOException {
        Path dir = workspace.publicDir(SITE);
        Files.createDirectories(dir);
        Files.writeString(dir.resolve("index.html"), html);
        Files.writeString(dir.resolve("styles.css"), "body{margin:0}");
    }

    @Test
    @DisplayName("发布把产物复制到 deploy/s/{slug}，并记录一条 LIVE")
    void deployCopiesArtifacts() throws IOException {
        writeSite("<html>v1</html>");

        Deployment record = deploy.deploy(SITE, SLUG, 1);

        assertThat(record.getStatus()).isEqualTo(DeployStatus.LIVE);
        assertThat(record.getUrl()).isEqualTo("/s/" + SLUG + "/");
        assertThat(record.getEntryPath()).isEqualTo("s/" + SLUG + "/index.html");
        assertThat(record.getFiles()).isEqualTo(2);

        Path deployed = workspace.deploySiteDir(SLUG);
        assertThat(deployed.resolve("index.html")).exists();
        assertThat(Files.readString(deployed.resolve("index.html"))).contains("v1");
        assertThat(deploy.isLive(SLUG)).isTrue();
    }

    @Test
    @DisplayName("重复发布是幂等的：内容更新但不产生重复目录")
    void redeployIsIdempotent() throws IOException {
        writeSite("<html>v1</html>");
        deploy.deploy(SITE, SLUG, 1);

        writeSite("<html>v2</html>");
        deploy.deploy(SITE, SLUG, 2);

        Path deployed = workspace.deploySiteDir(SLUG);
        assertThat(Files.readString(deployed.resolve("index.html"))).contains("v2");
        try (var files = Files.list(workspace.deployRoot())) {
            assertThat(files.count()).isEqualTo(1);
        }
        assertThat(deploy.history(SITE)).hasSize(2);
    }

    @Test
    @DisplayName("撤除后目录消失，isLive 为 false，并记录一条 REMOVED")
    void undeployRemovesArtifacts() throws IOException {
        writeSite("<html>v1</html>");
        deploy.deploy(SITE, SLUG, 1);

        deploy.undeploy(SITE, SLUG);

        assertThat(workspace.deploySiteDir(SLUG)).doesNotExist();
        assertThat(deploy.isLive(SLUG)).isFalse();
        assertThat(deploy.history(SITE))
                .extracting(Deployment::getStatus)
                .contains(DeployStatus.REMOVED);
    }

    @Test
    @DisplayName("撤除不存在的站点也不报错（幂等）")
    void undeployIsIdempotent() {
        deploy.undeploy(SITE, "never-deployed");
        assertThat(deploy.history(SITE)).hasSize(1);
    }

    @Test
    @DisplayName("产物校验失败时抛出异常，并留下一条 FAILED 记录，目标目录不受影响")
    void failedDeployLeavesSiteUntouched() throws IOException {
        writeSite("<html>good</html>");
        deploy.deploy(SITE, SLUG, 1);

        // 往源目录塞一个非法文件，模拟"改坏了"
        Files.writeString(workspace.publicDir(SITE).resolve("evil.sh"), "rm -rf /");

        assertThatThrownBy(() -> deploy.deploy(SITE, SLUG, 2))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("不允许的文件后缀");

        // 已上线的旧版本仍然完好
        assertThat(Files.readString(workspace.deploySiteDir(SLUG).resolve("index.html")))
                .contains("good");
        List<Deployment> history = deploy.history(SITE);
        assertThat(history.get(0).getStatus()).isEqualTo(DeployStatus.FAILED);
        assertThat(history.get(0).getMessage()).contains("不允许的文件后缀");
    }

    @Test
    @DisplayName("发布不留下 staging 临时目录")
    void leavesNoStaging() throws IOException {
        writeSite("<html>v1</html>");
        deploy.deploy(SITE, SLUG, 1);

        Path stagingRoot = workspace.deployRoot().getParent().resolve(".staging");
        if (Files.exists(stagingRoot)) {
            try (var files = Files.list(stagingRoot)) {
                assertThat(files.count()).isZero();
            }
        }
    }

    @Test
    @DisplayName("★ 根目录没有 index.html（只有 home.html）→ 发布被拒，并指出可能原因")
    void missingIndexHtmlIsRejected() throws IOException {
        Path publicDir = workspace.publicDir(SITE);
        Files.createDirectories(publicDir);
        // AI 常犯的错：把首页写成 home.html / main.html，或者塞进了子目录
        Files.writeString(publicDir.resolve("home.html"), "<html>首页写错了名字</html>");

        assertThatThrownBy(() -> deploy.deploy(SITE, SLUG, 1))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("站点根目录缺少 index.html，发布已取消")
                // 文案要指路：说清可能是"别的文件名"或"子目录"，以及正确写法
                .hasMessageContaining("home.html")
                .hasMessageContaining("子目录")
                .hasMessageContaining("public/index.html")
                .extracting(e -> ((BizException) e).errorCode())
                .isEqualTo(ErrorCode.ARTIFACT_INVALID);

        // 目标目录没被碰过，库里留下一条 FAILED（"发起过一次发布"必须留痕）
        assertThat(workspace.deploySiteDir(SLUG)).doesNotExist();
        assertThat(deploy.history(SITE))
                .extracting(Deployment::getStatus)
                .contains(DeployStatus.FAILED);
    }

    @Test
    @DisplayName("★ index.html 只在子目录里也不算：nginx 的 /s/<slug>/ 只认根目录那一份")
    void indexInSubdirectoryIsNotEnough() throws IOException {
        Path publicDir = workspace.publicDir(SITE);
        Files.createDirectories(publicDir.resolve("pages"));
        Files.writeString(publicDir.resolve("pages").resolve("index.html"), "<html>藏在子目录</html>");

        assertThatThrownBy(() -> deploy.deploy(SITE, SLUG, 1))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("站点根目录缺少 index.html");
        assertThat(workspace.deploySiteDir(SLUG)).doesNotExist();
    }

    @Test
    @DisplayName("★ 发布漂移：手工删掉 deploy/s/<slug>/ 之后，缺失原因能被检测到（只报不修）")
    void driftIsDetectedAfterArtifactIsGone() throws IOException {
        writeSite("<html>v1</html>");
        deploy.deploy(SITE, SLUG, 1);

        // 一致时：返回 null（"没漂"）
        assertThat(deploy.missingArtifactReason(SLUG)).isNull();

        // 排查问题的人常干的事：把产物目录删掉
        Path deployed = workspace.deploySiteDir(SLUG);
        FileOps.deleteTree(deployed);
        assertThat(deploy.missingArtifactReason(SLUG))
                .as("目录都没了")
                .contains("deploy/s/" + SLUG + "/");

        // 目录在、但首页没了（半删 / 卷挂载出问题）
        Files.createDirectories(deployed);
        assertThat(deploy.missingArtifactReason(SLUG))
                .as("目录在、index.html 不在")
                .contains("index.html");

        // 补回首页 → 又一致了（检测是只读的，不会顺手重建任何东西）
        Files.writeString(deployed.resolve("index.html"), "<html>v1</html>");
        assertThat(deploy.missingArtifactReason(SLUG)).isNull();
    }

    @Test
    @DisplayName("非法 slug 被拒绝，不会写出目录")
    void rejectsIllegalSlug() {
        assertThatThrownBy(() -> deploy.deploy(SITE, "../evil", 1))
                .isInstanceOf(BizException.class);
        assertThatThrownBy(() -> deploy.undeploy(SITE, "../evil"))
                .isInstanceOf(BizException.class);
    }

    // ------------------------------------------------------------ 发布排除（AI 装包 / 写配置留下的垃圾）

    @Test
    @DisplayName("★ .npm-cache / node_modules 里的文件不进发布产物，但正常资源 img/logo.png 在")
    void junkFilesAreNotPublished() throws IOException {
        writeSite("<html>v1</html>");
        Path publicDir = workspace.publicDir(SITE);

        // harness 顺手留下的工程文件与依赖缓存
        Files.writeString(publicDir.resolve(".gitignore"), "node_modules/\n*.log\n");
        Files.writeString(publicDir.resolve("package.json"), "{\"name\":\"site\"}");
        Files.writeString(publicDir.resolve("package-lock.json"), "{}");
        Path npmCache = Files.createDirectories(publicDir.resolve(".npm-cache"));
        Files.writeString(npmCache.resolve("index-v5"), "cacache");
        Path modules = Files.createDirectories(publicDir.resolve("node_modules").resolve("react"));
        Files.writeString(modules.resolve("index.js"), "module.exports={}");
        Files.writeString(publicDir.resolve("npm-debug.log"), "boom");
        // 正常资源：一张图片和字体目录
        Path images = Files.createDirectories(publicDir.resolve("img"));
        Files.write(images.resolve("logo.png"), new byte[]{(byte) 0x89, 'P', 'N', 'G'});
        Path fonts = Files.createDirectories(publicDir.resolve("fonts"));
        Files.write(fonts.resolve("zh.woff2"), new byte[]{1, 2, 3, 4});

        Deployment record = deploy.deploy(SITE, SLUG, 1);

        Path deployed = workspace.deploySiteDir(SLUG);
        // 站点内容在（含深层资源目录）
        assertThat(deployed.resolve("index.html")).exists();
        assertThat(deployed.resolve("styles.css")).exists();
        assertThat(deployed.resolve("img").resolve("logo.png")).exists();
        assertThat(deployed.resolve("fonts").resolve("zh.woff2")).exists();
        // 工程垃圾一个都不在
        assertThat(deployed.resolve(".gitignore")).doesNotExist();
        assertThat(deployed.resolve("package.json")).doesNotExist();
        assertThat(deployed.resolve("package-lock.json")).doesNotExist();
        assertThat(deployed.resolve(".npm-cache")).doesNotExist();
        assertThat(deployed.resolve("node_modules")).doesNotExist();
        assertThat(deployed.resolve("npm-debug.log")).doesNotExist();

        // 记录里的文件数 = 真正发出去的那些（index.html + styles.css + logo.png + zh.woff2）
        assertThat(record.getStatus()).isEqualTo(DeployStatus.LIVE);
        assertThat(record.getFiles()).isEqualTo(4);
    }

    @Test
    @DisplayName("★ 排除在校验之前：public/.npm-cache 塞 2000 个文件，发布仍然成功（不会撞 max-site-files=1000）")
    void exclusionHappensBeforeVerification() throws IOException {
        writeSite("<html>v1</html>");
        Path npmCache = Files.createDirectories(workspace.publicDir(SITE).resolve(".npm-cache"));
        // 真实的 .npm-cache 动辄几万个文件：这里 2000 个已经超过默认上限 1000
        for (int i = 0; i < 2000; i++) {
            Files.writeString(npmCache.resolve("content-" + i), "x");
        }
        assertThat(settings.intValue(AppSetting.MAX_SITE_FILES)).isEqualTo(1000);

        Deployment record = deploy.deploy(SITE, SLUG, 1);

        assertThat(record.getStatus()).isEqualTo(DeployStatus.LIVE);
        assertThat(record.getFiles()).isEqualTo(2); // index.html + styles.css，缓存一个都不算
        assertThat(workspace.deploySiteDir(SLUG).resolve(".npm-cache")).doesNotExist();
        assertThat(workspace.deploySiteDir(SLUG).resolve("index.html")).exists();
    }

    @Test
    @DisplayName("★ 排完之后一个可发布文件都没有 → 发布失败，消息说清「没有可发布的页面内容」")
    void nothingPublishableFails() throws IOException {
        Path publicDir = workspace.publicDir(SITE);
        Files.createDirectories(publicDir);
        Files.writeString(publicDir.resolve(".gitignore"), "node_modules/\n");

        assertThatThrownBy(() -> deploy.deploy(SITE, SLUG, 1))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("没有可发布的页面内容")
                .extracting(e -> ((BizException) e).errorCode())
                .isEqualTo(ErrorCode.ARTIFACT_INVALID);

        assertThat(workspace.deploySiteDir(SLUG)).doesNotExist();
        assertThat(deploy.history(SITE))
                .extracting(Deployment::getStatus)
                .contains(DeployStatus.FAILED);
    }

    @Test
    @DisplayName("★ 按站点聚合：一个站点一条，REMOVED 不算上线，只剩 REMOVED 的站点仍然出现")
    void summarizeBySite() throws IOException {
        writeSite("<html>v1</html>");
        deploy.deploy(SITE, SLUG, 1);
        deploy.undeploy(SITE, SLUG);              // 撤除标记：不是一次上线
        writeSite("<html>v2</html>");
        deploy.deploy(SITE, SLUG, 2);

        // 从没成功上线、只有一条撤除记录的站点（例如被管理员直接下线的草稿站）
        deploy.undeploy("site_2", "only-removed");

        List<SiteDeploymentSummary> summaries = deploy.summarize(List.of(SITE, "site_2"));

        // 上线过的排前面，只剩撤除记录的排最后
        assertThat(summaries).extracting(SiteDeploymentSummary::siteId)
                .containsExactly(SITE, "site_2");

        SiteDeploymentSummary deployed = summaries.get(0);
        assertThat(deployed.latestVersion()).isEqualTo(2);
        assertThat(deployed.latestStatus()).isEqualTo(DeployStatus.LIVE);
        assertThat(deployed.files()).isEqualTo(2);
        // v1 + v2 两次真实上线，那条 REMOVED 不算
        assertThat(deployed.deployCount()).isEqualTo(2);
        assertThat(deployed.lastDeployedAt()).isNotNull();

        SiteDeploymentSummary removedOnly = summaries.get(1);
        assertThat(removedOnly.latestVersion()).isNull();
        assertThat(removedOnly.latestStatus()).isNull();
        assertThat(removedOnly.deployCount()).isZero();
        assertThat(removedOnly.lastDeployedAt()).isNull();

        assertThat(deploy.countSites(List.of(SITE, "site_2"))).isEqualTo(2);
        assertThat(deploy.summarize(List.of())).isEmpty();
        assertThat(deploy.countSites(List.of())).isZero();
    }
}
