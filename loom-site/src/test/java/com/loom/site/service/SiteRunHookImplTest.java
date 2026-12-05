package com.loom.site.service;

import com.loom.agent.service.CatalogService;
import com.loom.agent.service.SessionService;
import com.loom.common.config.LoomProperties;
import com.loom.common.settings.SettingsService;
import com.loom.common.util.IdGen;
import com.loom.common.workspace.WorkspaceStore;
import com.loom.deploy.repository.DeploymentMapper;
import com.loom.deploy.service.ArtifactVerifier;
import com.loom.deploy.service.DeployService;
import com.loom.site.SiteTestApplication;
import com.loom.site.dto.SiteDtos;
import com.loom.site.model.Site;
import com.loom.site.model.SiteStatus;
import com.loom.site.repository.SiteMapper;
import com.loom.user.service.UserService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 运行结束回写站点的行为测试 —— 关键是<b>什么时候推进状态</b>。
 *
 * <p>判据已经改成"public/ 里有没有可发布的页面内容"（{@link SiteContent}），
 * 不再是"这一轮有没有文件变化"。这里钉住三条行为：
 * <ol>
 *   <li>只改了一个 {@code .gitignore} 的一轮 → 状态<b>不动</b>（线上事故的复现）；</li>
 *   <li>有内容的一轮 → {@code DRAFT → READY}；</li>
 *   <li>已经是 {@code READY / PUBLISHED} 的站点，只动 {@code .gitignore} 也<b>不会</b>被改回去。</li>
 * </ol>
 *
 * <p>站点 / 部署记录走真实 MySQL（{@code loom_test}，{@code @Transactional} 结束回滚），
 * 工作区与 Git 仓库走 {@code @TempDir}。
 */
@SpringBootTest(classes = SiteTestApplication.class)
@Transactional
class SiteRunHookImplTest {

    private static final String OWNER = "u_1";

    @TempDir
    Path dataDir;

    @Autowired
    private SiteMapper siteMapper;

    @Autowired
    private DeploymentMapper deploymentMapper;

    @Autowired
    private TransactionTemplate transactionTemplate;

    @Autowired
    private CatalogService catalog;

    @Autowired
    private SessionService sessions;

    @Autowired
    private CategoryService categories;

    @Autowired
    private UserService userService;

    @Autowired
    private SettingsService settings;

    @Autowired
    private LoomProperties configured;

    private WorkspaceStore workspace;
    private DeployService deploy;
    private SiteService sites;
    private SiteRunHookImpl hook;

    @BeforeEach
    void setUp() {
        LoomProperties props = new LoomProperties(
                dataDir.toString(), configured.secretKey(), configured.gitExe());
        workspace = new WorkspaceStore(props);
        deploy = new DeployService(
                workspace, deploymentMapper, new ArtifactVerifier(), settings);
        SiteVersionService versions = new SiteVersionService(workspace, props);
        sites = new SiteService(siteMapper, workspace, versions, deploy, sessions, catalog,
                userService, categories, transactionTemplate);
        hook = new SiteRunHookImpl(siteMapper, sites, versions, workspace);
    }

    // ------------------------------------------------------------ 用例

    @Test
    @DisplayName("★ 只写了一个 .gitignore 的一轮 → 状态不推进，也不报失败")
    void gitignoreOnlyRoundKeepsDraft() throws IOException {
        Site site = site(SiteStatus.DRAFT);
        Files.writeString(publicDir(site).resolve(".gitignore"), "node_modules/\n*.log\n");

        Object result = hook.onRunSucceeded(site.getId(), "ses_1", 12);

        // 状态原地不动：DRAFT 说明"还不能发布"
        assertThat(siteMapper.selectById(site.getId()).getStatus()).isEqualTo(SiteStatus.DRAFT);
        // 但也没失败：返回的站点视图是正常的，updatedAt 照常刷新
        assertThat(result).isInstanceOf(SiteDtos.SiteView.class);
        assertThat(siteMapper.selectById(site.getId()).getUpdatedAt()).isNotNull();
    }

    @Test
    @DisplayName("★ 只有样式、没有页面的那一轮 → 同样不推进（这一轮可能只是改了个颜色）")
    void stylesOnlyRoundKeepsDraft() throws IOException {
        Site site = site(SiteStatus.DRAFT);
        Files.writeString(publicDir(site).resolve("styles.css"), "body{margin:0}");

        hook.onRunSucceeded(site.getId(), "ses_2", 8);

        assertThat(siteMapper.selectById(site.getId()).getStatus()).isEqualTo(SiteStatus.DRAFT);
    }

    @Test
    @DisplayName("★ 写出了可发布的页面 → DRAFT 推到 READY（原有行为保住）")
    void contentRoundAdvancesToReady() throws IOException {
        Site site = site(SiteStatus.DRAFT);
        Files.writeString(publicDir(site).resolve("index.html"),
                "<!doctype html><html><body>年年有鱼</body></html>", StandardCharsets.UTF_8);

        hook.onRunSucceeded(site.getId(), "ses_3", 64);

        assertThat(siteMapper.selectById(site.getId()).getStatus()).isEqualTo(SiteStatus.READY);
    }

    @Test
    @DisplayName("★ 已经 READY 的站点，这一轮只动了 .gitignore → 不会被改回 DRAFT")
    void readySiteIsNeverDowngraded() throws IOException {
        Site site = site(SiteStatus.READY);
        Files.writeString(publicDir(site).resolve("index.html"), "<h1>v1</h1>");
        Files.writeString(publicDir(site).resolve(".gitignore"), "node_modules/\n");

        hook.onRunSucceeded(site.getId(), "ses_4", 5);

        assertThat(siteMapper.selectById(site.getId()).getStatus()).isEqualTo(SiteStatus.READY);
    }

    @Test
    @DisplayName("★ 已经 PUBLISHED 的站点，这一轮只动了 .gitignore → 仍然是 PUBLISHED")
    void publishedSiteIsNeverDowngraded() throws IOException {
        Site site = site(SiteStatus.PUBLISHED);
        Files.writeString(publicDir(site).resolve("index.html"), "<h1>v1</h1>");
        Files.writeString(publicDir(site).resolve(".gitignore"), "node_modules/\n");

        hook.onRunSucceeded(site.getId(), "ses_5", 5);

        assertThat(siteMapper.selectById(site.getId()).getStatus()).isEqualTo(SiteStatus.PUBLISHED);
    }

    @Test
    @DisplayName("★ 事故复现：先 12 字节 .gitignore、再写出页面 —— 只有第二轮才让站点变 READY")
    void incidentReplay() throws IOException {
        Site site = site(SiteStatus.DRAFT);

        // 第一次运行：只有 .gitignore（线上就是这么"成功"的）
        Files.writeString(publicDir(site).resolve(".gitignore"), "node_modules/\n");
        hook.onRunSucceeded(site.getId(), "ses_6", 12);
        assertThat(siteMapper.selectById(site.getId()).getStatus()).isEqualTo(SiteStatus.DRAFT);

        // 第二次运行：真的把页面写出来了
        Files.writeString(publicDir(site).resolve("index.html"), "<h1>真正的站点</h1>");
        hook.onRunSucceeded(site.getId(), "ses_7", 12);
        assertThat(siteMapper.selectById(site.getId()).getStatus()).isEqualTo(SiteStatus.READY);
    }

    @Test
    @DisplayName("自动发布的站点：没有内容时不尝试发布（不会产生 FAILED 部署记录）")
    void autoPublishWaitsForContent() throws IOException {
        Site site = site(SiteStatus.DRAFT);
        site.setAutoPublish(true);
        siteMapper.updateById(site);
        Files.writeString(publicDir(site).resolve(".gitignore"), "node_modules/\n");

        hook.onRunSucceeded(site.getId(), "ses_8", 3);

        assertThat(deploymentHistory(site)).isEmpty();
        assertThat(siteMapper.selectById(site.getId()).getStatus()).isEqualTo(SiteStatus.DRAFT);
    }

    @Test
    @DisplayName("自动发布的站点：有内容的那一轮照旧自动发布成 PUBLISHED")
    void autoPublishStillWorksWithContent() throws IOException {
        Site site = site(SiteStatus.DRAFT);
        site.setAutoPublish(true);
        siteMapper.updateById(site);
        Files.writeString(publicDir(site).resolve("index.html"), "<h1>直接公开</h1>");

        hook.onRunSucceeded(site.getId(), "ses_9", 30);

        assertThat(siteMapper.selectById(site.getId()).getStatus()).isEqualTo(SiteStatus.PUBLISHED);
        assertThat(deploymentHistory(site)).isNotEmpty();
        assertThat(workspace.deploySiteDir(site.getSlug()).resolve("index.html")).exists();
    }

    // ------------------------------------------------------------ 辅助

    /** 直接落一行站点（不经过建站流程）：这个测试只关心"运行结束回写"这一步 */
    private Site site(SiteStatus status) throws IOException {
        Site site = new Site();
        site.setId(IdGen.of("site"));
        site.setOwnerId(OWNER);
        site.setName("运行回写测试站");
        site.setSlug("hook-" + IdGen.of("t").substring(2));
        site.setStatus(status);
        site.setDeployVersion(0);
        siteMapper.insert(site);
        Files.createDirectories(workspace.publicDir(site.getId()));
        return site;
    }

    private Path publicDir(Site site) {
        return workspace.publicDir(site.getId());
    }

    private java.util.List<com.loom.deploy.model.Deployment> deploymentHistory(Site site) {
        return deploy.history(site.getId());
    }
}
