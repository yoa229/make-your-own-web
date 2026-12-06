package com.loom.admin.service;

import com.loom.admin.AdminTestApplication;
import com.loom.admin.dto.AdminDtos;
import com.loom.common.api.PageQuery;
import com.loom.common.util.FileOps;
import com.loom.common.util.IdGen;
import com.loom.common.util.Timestamps;
import com.loom.common.workspace.WorkspaceStore;
import com.loom.deploy.model.DeployStatus;
import com.loom.deploy.model.Deployment;
import com.loom.deploy.repository.DeploymentMapper;
import com.loom.site.model.Site;
import com.loom.site.model.SiteStatus;
import com.loom.site.repository.SiteMapper;
import com.loom.user.model.Role;
import com.loom.user.model.User;
import com.loom.user.service.UserService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.transaction.annotation.Transactional;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 管理端「部署记录」的聚合视图（{@code GET /api/admin/deployments}）。
 *
 * <p>这块列表<b>一个站点一行</b>，不是一次上线一行 —— 用户看到的乱象是
 * "同一个站点出现四行、REMOVED 撤除标记也混在里面、站点删除后还能点下线然后报找不到站点"。
 * 所以这里逐条钉住聚合规则：
 * <ul>
 *   <li>只列<b>站点仍然存在</b>的记录；</li>
 *   <li>{@code REMOVED} 不算一次上线（但只剩它的站点仍然要出现一行）；</li>
 *   <li>最新版本 / 状态 / 文件 / 体积取最新一条真实记录；{@code deployCount} 数真实的次数；</li>
 *   <li>按最近上线时间倒序，{@code limit} 限制的是站点数。</li>
 * </ul>
 *
 * <p>部署记录直接由 {@link DeploymentMapper} 落库（不经过 {@code DeployService.deploy}）：
 * 这些规则的输入是"库里有哪几种记录"，不需要每次都真的复制一遍产物目录。
 * {@code @Transactional} 让用例结束自动回滚，{@code loom_test} 里不留数据。
 */
@SpringBootTest(classes = AdminTestApplication.class)
@Transactional
class AdminDeploymentsTest {

    @Autowired
    private AdminService admin;

    @Autowired
    private UserService userService;

    @Autowired
    private SiteMapper siteMapper;

    @Autowired
    private DeploymentMapper deploymentMapper;

    /** 发布产物目录（{@code {data}/deploy/s}）：漂移检查必须打真实磁盘 */
    @Autowired
    private WorkspaceStore workspace;

    private User owner;

    @BeforeEach
    void setUp() {
        owner = userService.create("deploy@loom.local", "loom123456", "林知夏", Role.USER, 2);
    }

    @Test
    @DisplayName("★ 一个站点一行：同一站点的多个版本不再各占一行")
    void oneRowPerSite() {
        Site site = aliveSite("site_agg01", "森野花房", "senye");
        live(site, 1, 2, 100);
        live(site, 2, 3, 300);

        List<AdminDtos.DeploymentView> rows = admin.deployments(PageQuery.of(0, 50)).items();

        assertThat(rows).hasSize(1);
        AdminDtos.DeploymentView row = rows.get(0);
        assertThat(row.siteId()).isEqualTo(site.getId());
        assertThat(row.slug()).isEqualTo("senye");
        assertThat(row.name()).isEqualTo("森野花房");
        assertThat(row.ownerNickname()).isEqualTo("林知夏");
        assertThat(row.siteStatus()).isEqualTo(SiteStatus.DRAFT.name());
        assertThat(row.latestVersion()).isEqualTo(2);
        assertThat(row.latestStatus()).isEqualTo(DeployStatus.LIVE.name());
        assertThat(row.files()).isEqualTo(3);
        assertThat(row.bytes()).isEqualTo(300);
        assertThat(row.deployCount()).isEqualTo(2);
        assertThat(row.lastDeployedAt()).isNotNull();
        // DRAFT 站点即使有 LIVE 记录也不算漂移：非 PUBLISHED 本来就不该有"在线产物"这个承诺
        assertThat(row.drift()).isFalse();
        assertThat(row.driftReason()).isNull();
    }

    @Test
    @DisplayName("★ 站点已软删除：它的记录整条消失（管理端对已删站点没有任何动作可做）")
    void deletedSiteIsHidden() {
        Site alive = aliveSite("site_keep01", "还在的站", "keep-me");
        live(alive, 1, 1, 10);

        Site deleted = aliveSite("site_gone01", "删掉的站", "gone-me");
        live(deleted, 1, 2, 20);
        removed(deleted);
        // 软删除：deleted_at 与 DELETED 状态一起写
        deleted.setStatus(SiteStatus.DELETED);
        deleted.setDeletedAt(Timestamps.now());
        deleted.setUpdatedAt(Timestamps.now());
        siteMapper.updateById(deleted);

        List<AdminDtos.DeploymentView> rows = admin.deployments(PageQuery.of(0, 50)).items();

        assertThat(rows).extracting(AdminDtos.DeploymentView::siteId)
                .containsExactly(alive.getId());
        assertThat(rows).extracting(AdminDtos.DeploymentView::slug).doesNotContain("gone-me");
    }

    @Test
    @DisplayName("★ 排除 REMOVED：最新字段取最新一条真实记录，deployCount 不数撤除标记")
    void removedRowsAreExcluded() {
        Site site = aliveSite("site_rm01", "森野花房", "rm-check");
        live(site, 1, 3, 4345);
        removed(site);                       // 撤除标记：version = 0 的伪记录
        live(site, 2, 3, 4345);
        removed(site);                       // 又撤除一次（列表加载时不应该被它带偏）

        List<AdminDtos.DeploymentView> rows = admin.deployments(PageQuery.of(0, 50)).items();

        assertThat(rows).hasSize(1);
        AdminDtos.DeploymentView row = rows.get(0);
        // v2 是最近一条真实上线，不是那条 REMOVED
        assertThat(row.latestVersion()).isEqualTo(2);
        assertThat(row.latestStatus()).isEqualTo(DeployStatus.LIVE.name());
        assertThat(row.files()).isEqualTo(3);
        assertThat(row.bytes()).isEqualTo(4345);
        // 两次 REMOVED 都不算上线
        assertThat(row.deployCount()).isEqualTo(2);
    }

    @Test
    @DisplayName("★ 只剩 REMOVED 的站点仍然出现一行：最新字段为空、上线次数 0（不编一个 v0）")
    void removedOnlySiteStillListed() {
        Site site = aliveSite("site_only_rm", "撤下来的站", "only-removed");
        removed(site);

        List<AdminDtos.DeploymentView> rows = admin.deployments(PageQuery.of(0, 50)).items();

        assertThat(rows).hasSize(1);
        AdminDtos.DeploymentView row = rows.get(0);
        assertThat(row.siteId()).isEqualTo(site.getId());
        assertThat(row.latestVersion()).isNull();
        assertThat(row.latestStatus()).isNull();
        assertThat(row.files()).isZero();
        assertThat(row.bytes()).isZero();
        assertThat(row.deployCount()).isZero();
        assertThat(row.lastDeployedAt()).isNull();
    }

    @Test
    @DisplayName("失败的那次上线也计入次数，最新状态显示 FAILED")
    void failedDeployIsTheLatestResult() {
        Site site = aliveSite("site_fail01", "失败的站", "fail-me");
        live(site, 1, 2, 200);
        failed(site, 2);
        removed(site);

        AdminDtos.DeploymentView row = admin.deployments(PageQuery.of(0, 50)).items().get(0);

        assertThat(row.latestVersion()).isEqualTo(2);
        assertThat(row.latestStatus()).isEqualTo(DeployStatus.FAILED.name());
        assertThat(row.deployCount()).isEqualTo(2);
    }

    @Test
    @DisplayName("★ 按最近上线时间倒序；limit 限制的是站点数，不是记录数")
    void newestFirstAndLimitedBySites() {
        Site old = aliveSite("site_old01", "先上线的", "old-one");
        live(old, 1, 1, 10);
        live(old, 2, 1, 10);
        live(old, 3, 1, 10);

        Site recent = aliveSite("site_new01", "后上线的", "new-one");
        live(recent, 1, 1, 10);

        Site onlyRemoved = aliveSite("site_rm02", "只有撤除记录", "rm-only-two");
        removed(onlyRemoved);

        List<AdminDtos.DeploymentView> all = admin.deployments(PageQuery.of(0, 50)).items();
        assertThat(all).extracting(AdminDtos.DeploymentView::slug)
                .containsExactly("new-one", "old-one", "rm-only-two");

        // limit 砍的是站点：老站点有 3 条记录，也只占一行
        List<AdminDtos.DeploymentView> limited = admin.deployments(PageQuery.of(0, 2)).items();
        assertThat(limited).extracting(AdminDtos.DeploymentView::slug)
                .containsExactly("new-one", "old-one");
    }

    @Test
    @DisplayName("★ 分页是站点维度的：total = 站点数，页大小数的是站点，一个站点 3 条记录仍只占 1 行")
    void paginationCountsSitesNotRecords() {
        Site first = aliveSite("site_pg01", "最早", "pg-one");
        live(first, 1, 1, 10);
        live(first, 2, 1, 10);
        live(first, 3, 1, 10);

        Site second = aliveSite("site_pg02", "中间", "pg-two");
        live(second, 1, 1, 10);

        Site third = aliveSite("site_pg03", "最新", "pg-three");
        live(third, 1, 1, 10);

        // 一页 2 个站点（记录一共 5 条）：total 必须是 3，不能是 5
        var page0 = admin.deployments(PageQuery.of(0, 2));
        assertThat(page0.total()).isEqualTo(3);
        assertThat(page0.pages()).isEqualTo(2);
        assertThat(page0.page()).isZero();
        assertThat(page0.size()).isEqualTo(2);
        assertThat(page0.items()).extracting(AdminDtos.DeploymentView::slug)
                .containsExactly("pg-three", "pg-two");

        var page1 = admin.deployments(PageQuery.of(1, 2));
        assertThat(page1.total()).isEqualTo(3);
        assertThat(page1.items()).extracting(AdminDtos.DeploymentView::slug)
                .containsExactly("pg-one");
        // 最早那个站点有 3 次上线，聚合字段仍然完整
        assertThat(page1.items().get(0).deployCount()).isEqualTo(3);
        assertThat(page1.items().get(0).latestVersion()).isEqualTo(3);

        // 页码越界：空页，不报错，total 照常
        var beyond = admin.deployments(PageQuery.of(99, 2));
        assertThat(beyond.items()).isEmpty();
        assertThat(beyond.total()).isEqualTo(3);
        assertThat(beyond.pages()).isEqualTo(2);
    }

    @Test
    @DisplayName("★ 没有任何部署记录：total=0、pages=0，不报错")
    void emptyDeploymentsPage() {
        aliveSite("site_empty", "从没上线过", "never-deployed");

        var page = admin.deployments(PageQuery.of(0, 20));

        assertThat(page.items()).isEmpty();
        assertThat(page.total()).isZero();
        assertThat(page.pages()).isZero();
    }

    @Test
    @DisplayName("★ 概览的 deployments 是站点数，与列表行数一致（不是记录数）")
    void overviewCountsSitesNotRecords() {
        Site a = aliveSite("site_ov01", "第一个", "ov-one");
        live(a, 1, 1, 10);
        live(a, 2, 1, 10);
        removed(a);
        Site b = aliveSite("site_ov02", "第二个", "ov-two");
        live(b, 1, 1, 10);

        // 站点已删除的记录不参与；从没部署过的活站点也不参与
        Site gone = aliveSite("site_ov03", "删掉的", "ov-three");
        live(gone, 1, 1, 10);
        gone.setStatus(SiteStatus.DELETED);
        gone.setDeletedAt(Timestamps.now());
        siteMapper.updateById(gone);
        aliveSite("site_ov04", "没上线过", "ov-four");

        assertThat(admin.overview().deployments()).isEqualTo(2);
        assertThat(admin.deployments(PageQuery.of(0, 50)).items()).hasSize(2);
    }

    @Test
    @DisplayName("★ 发布漂移：PUBLISHED 但磁盘上没有 deploy/s/{slug}/index.html → drift=true + 原因")
    void publishedSiteWithoutArtifactIsDrift() throws IOException {
        Site site = aliveSite("site_drift01", "漂了的站", "drift-me");
        live(site, 1, 2, 100);
        publish(site);

        Path artifact = workspace.deploySiteDir("drift-me");
        FileOps.deleteTree(artifact); // 从"没有产物"这个现实出发（手工清理过 deploy/s/）
        try {
            AdminDtos.DeploymentView row = rowOf(site);
            assertThat(row.siteStatus()).isEqualTo(SiteStatus.PUBLISHED.name());
            assertThat(row.drift()).isTrue();
            assertThat(row.driftReason()).contains("deploy/s/drift-me/");

            // 启动时的核查走同一套判据（每条的 WARN 在 AdminService 里打）
            assertThat(admin.auditPublishedDrift())
                    .extracting(AdminService.PublishedDrift::siteId)
                    .contains(site.getId());

            // 产物回来了 → 不再漂（检测是只读的，不会自己重建任何东西）
            Files.createDirectories(artifact);
            Files.writeString(artifact.resolve("index.html"), "<html>回来了</html>");

            AdminDtos.DeploymentView healed = rowOf(site);
            assertThat(healed.drift()).isFalse();
            assertThat(healed.driftReason()).isNull();
            assertThat(admin.auditPublishedDrift()).isEmpty();
        } finally {
            // @Transactional 只回滚数据库，磁盘要自己清（否则会影响后面跑的用例）
            FileOps.deleteTree(artifact);
        }
    }

    // ------------------------------------------------------------ 造数据

    private Site aliveSite(String id, String name, String slug) {
        Site site = new Site();
        site.setId(id);
        site.setOwnerId(owner.getId());
        site.setName(name);
        site.setSlug(slug);
        site.setStatus(SiteStatus.DRAFT);
        siteMapper.insert(site);
        return site;
    }

    /** 把这个站点置成"已公开"：此后磁盘上就该有产物，否则就是漂移 */
    private void publish(Site site) {
        site.setStatus(SiteStatus.PUBLISHED);
        site.setPublishedAt(Timestamps.now());
        site.setUpdatedAt(Timestamps.now());
        siteMapper.updateById(site);
    }

    /** 部署记录列表里属于这个站点的那一行 */
    private AdminDtos.DeploymentView rowOf(Site site) {
        return admin.deployments(PageQuery.of(0, 50)).items().stream()
                .filter(row -> row.siteId().equals(site.getId()))
                .findFirst()
                .orElseThrow();
    }

    private void live(Site site, int version, int files, long bytes) {
        record(site, version, DeployStatus.LIVE, files, bytes);
    }

    private void failed(Site site, int version) {
        record(site, version, DeployStatus.FAILED, 0, 0);
    }

    /** 撤除标记：{@code version} 是伪值 0，{@code files/bytes} 也没有意义 */
    private void removed(Site site) {
        record(site, 0, DeployStatus.REMOVED, 0, 0);
    }

    private void record(Site site, int version, DeployStatus status, int files, long bytes) {
        Deployment record = new Deployment();
        record.setId(IdGen.of("dep"));
        record.setSiteId(site.getId());
        record.setSlug(site.getSlug());
        record.setVersion(version);
        record.setEntryPath("s/" + site.getSlug() + "/index.html");
        record.setUrl("/s/" + site.getSlug() + "/");
        record.setStatus(status);
        record.setFiles(files);
        record.setBytes(bytes);
        record.setFinishedAt(Timestamps.now());
        // created_at 默认就是 Timestamps.now()：同进程内严格递增，于是插入顺序 == 时间顺序
        deploymentMapper.insert(record);
    }
}
