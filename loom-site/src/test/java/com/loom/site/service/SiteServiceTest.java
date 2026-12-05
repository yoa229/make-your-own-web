package com.loom.site.service;

import com.loom.agent.service.CatalogService;
import com.loom.agent.service.SessionService;
import com.loom.common.api.BizException;
import com.loom.common.api.ErrorCode;
import com.loom.common.api.PageQuery;
import com.loom.common.config.LoomProperties;
import com.loom.common.settings.SettingsService;
import com.loom.common.workspace.WorkspaceStore;
import com.loom.deploy.repository.DeploymentMapper;
import com.loom.deploy.service.ArtifactVerifier;
import com.loom.deploy.service.DeployService;
import com.loom.site.SiteTestApplication;
import com.loom.site.dto.SiteDtos;
import com.loom.site.model.Site;
import com.loom.site.model.SiteStatus;
import com.loom.site.repository.SiteMapper;
import com.loom.user.model.User;
import com.loom.user.service.UserService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 站点服务的集成测试。
 *
 * <p>站点产物与 Git 历史是文件系统的东西，所以工作区仍然用 {@code @TempDir}；
 * 站点 / 会话 / 部署记录走真实 MySQL（{@code loom_test}），
 * 各模块的 Mapper 与 Service 都从上下文注入，{@link SiteService} 按生产的依赖图串起来。
 *
 * <p>{@code @Transactional} 让每个用例结束时回滚 —— 用例之间互不干扰，
 * {@code loom_test} 里也不会留下数据。
 */
@SpringBootTest(classes = SiteTestApplication.class)
@Transactional
class SiteServiceTest {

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

    /** 上下文里的那套配置（git 路径等），只把 data-dir 换成临时目录 */
    @Autowired
    private LoomProperties configured;

    /** 可调业务参数（发布上限等）来自真实设置表 */
    @Autowired
    private SettingsService settings;

    private LoomProperties props;
    private WorkspaceStore workspace;
    private SiteService sites;

    @BeforeEach
    void setUp() {
        props = new LoomProperties(
                dataDir.toString(), configured.secretKey(), configured.gitExe());
        workspace = new WorkspaceStore(props);

        DeployService deploy = new DeployService(
                workspace, deploymentMapper, new ArtifactVerifier(), settings);

        sites = new SiteService(siteMapper, workspace,
                new SiteVersionService(workspace, props), deploy, sessions, catalog,
                userService, categories, transactionTemplate);
    }

    private User owner() {
        return owner(2);
    }

    /** 配额可调的同一个作者：少数用例要造 3 个以上站点 */
    private User owner(int siteLimit) {
        User user = new User();
        user.setId(OWNER);
        user.setEmail("lin@loom.local");
        user.setNickname("林知夏");
        user.setUsername("lin");
        user.setInitial("林");
        user.setSiteLimit(siteLimit);
        return user;
    }

    private SiteDtos.CreateSiteRequest request(String name, String category, String visibility) {
        return new SiteDtos.CreateSiteRequest(
                name, "一间安静的小店", category, "dsh", "deepseek-flash", visibility);
    }

    private Site create(String name, String category, String visibility) {
        return create(owner(), name, category, visibility);
    }

    private Site create(User owner, String name, String category, String visibility) {
        return siteMapper.selectById(sites.create(owner, request(name, category, visibility)).site().id());
    }

    /**
     * 造一个"模型已经产出了一版"的站点：写一个真实的 index.html 并置 READY。
     *
     * <p>建站本身不再生成任何页面，所以凡是发布相关的用例都要自己先模拟一次
     * 模型落盘 —— 否则产物校验会因为"缺少 index.html"而拒绝，那是正确行为。
     */
    private Site readySite(String name, String category) throws Exception {
        return readySite(owner(), name, category);
    }

    private Site readySite(User owner, String name, String category) throws Exception {
        Site site = create(owner, name, category, "PRIVATE");
        Files.createDirectories(workspace.publicDir(site.getId()));
        Files.writeString(workspace.publicDir(site.getId()).resolve("index.html"),
                "<!doctype html><html><body>" + site.getName() + "</body></html>");
        site.setStatus(SiteStatus.READY);
        siteMapper.updateById(site);
        return site;
    }

    /** 走完"发布 → 管理员强制下线"的站点：下线原因 / 时间都已经落库 */
    private Site blockedSite(String name, String category, String reason) throws Exception {
        return blockedSite(owner(), name, category, reason);
    }

    private Site blockedSite(User owner, String name, String category, String reason) throws Exception {
        Site site = readySite(owner, name, category);
        sites.publish(owner.getId(), site.getId());
        sites.forceOffline(site.getId(), reason);
        return siteMapper.selectById(site.getId());
    }

    /**
     * 网站中心第一页的站点（站点数很少，一页 100 条足够）。
     *
     * <p>中心接口已经是分页的，测试里关心的是"哪些站点公开可见"，
     * 所以统一从这里取，不再直接调 {@code publicSites()}。
     */
    private List<SiteDtos.PublicSiteView> publicSites() {
        return sites.center(PageQuery.of(0, 100), null, null).items();
    }

    /** 重新上线申请队列的全部行（页大小 100 足够） */
    private List<Site> pendingRepublish() {
        return sites.findPendingRepublish(PageQuery.of(0, 100)).items();
    }

    @Test
    @DisplayName("创建站点：DRAFT、工作区为空、不生成任何页面、不产生提交、绑定主会话")
    void createSite() throws Exception {
        SiteDtos.CreatedSite created = sites.create(owner(), request("森野花房", "生活方式", "PRIVATE"));
        Site site = siteMapper.selectById(created.site().id());

        assertThat(site.getId()).startsWith("site_");
        assertThat(site.getStatus()).isEqualTo(SiteStatus.DRAFT);
        assertThat(site.isAutoPublish()).isFalse();
        assertThat(created.sessionId()).startsWith("ses_");
        assertThat(site.getMainSessionId()).isEqualTo(created.sessionId());

        // 系统不替用户编文案：tagline 留空，description 就是用户填的那句话
        assertThat(site.getTagline()).isNull();
        assertThat(site.getDescription()).isEqualTo("一间安静的小店");

        // public/ 建出来了，但一个文件都没有 —— 第一版必须由真实模型产出
        Path publicDir = workspace.publicDir(site.getId());
        assertThat(publicDir).exists();
        try (var files = Files.list(publicDir)) {
            assertThat(files).isEmpty();
        }

        // 没有内容就不该有"版本"：时间线应该是空的
        assertThat(new SiteVersionService(workspace, props).log(site.getId())).isEmpty();
    }

    @Test
    @DisplayName("选择「直接公开」会记下 autoPublish 意图，但创建时仍是 DRAFT")
    void publicIntentDoesNotPublishImmediately() {
        Site site = create("山雾咖啡", "咖啡与食物", "PUBLIC");

        assertThat(site.isAutoPublish()).isTrue();
        assertThat(site.getStatus()).isEqualTo(SiteStatus.DRAFT);
    }

    @Test
    @DisplayName("配额由服务端强制：第 3 个站点被拒绝")
    void quotaIsEnforced() {
        create("站点一", "生活方式", "PRIVATE");
        create("站点二", "阅读出版", "PRIVATE");

        assertThatThrownBy(() -> create("站点三", "建筑空间", "PRIVATE"))
                .isInstanceOf(BizException.class)
                .extracting(e -> ((BizException) e).errorCode())
                .isEqualTo(ErrorCode.SITE_QUOTA_EXCEEDED);
    }

    @Test
    @DisplayName("删除站点后立刻释放配额")
    void deleteReleasesQuota() {
        create("站点一", "生活方式", "PRIVATE");
        Site second = create("站点二", "阅读出版", "PRIVATE");

        sites.delete(OWNER, second.getId());

        assertThat(sites.countByOwner(OWNER)).isEqualTo(1);
        // 释放后可以再建
        assertThat(create("站点四", "音乐文化", "PRIVATE").getStatus()).isEqualTo(SiteStatus.DRAFT);
    }

    /**
     * {@code GET /api/users/me/quota} 的「已用位置」就是 {@link SiteService#countByOwner}。
     *
     * <p>软删除只把站点标成 {@code DELETED} + {@code deleted_at}，行本身还在库里
     * （产物与 Git 历史要留着），所以"按行数算已用"会多算。
     * 这里断言的是配额口径：行还在、计数已经把它排除。
     */
    @Test
    @DisplayName("★ 软删除的站点不计入 countByOwner（配额口径，历史行仍留在库里）")
    void countByOwnerIgnoresSoftDeleted() {
        create("站点一", "生活方式", "PRIVATE");
        Site second = create("站点二", "阅读出版", "PRIVATE");

        sites.delete(OWNER, second.getId());

        // 行还在：状态 DELETED 且带 deleted_at，只是不再参与配额
        Site raw = siteMapper.selectById(second.getId());
        assertThat(raw).isNotNull();
        assertThat(raw.getStatus()).isEqualTo(SiteStatus.DELETED);
        assertThat(raw.getDeletedAt()).isNotNull();
        // 权威口径：删除后只剩 1 个
        assertThat(sites.countByOwner(OWNER)).isEqualTo(1);
    }

    @Test
    @DisplayName("DRAFT 状态不允许发布")
    void draftCannotPublish() {
        Site site = create("纸间书店", "阅读出版", "PRIVATE");

        assertThatThrownBy(() -> sites.publish(OWNER, site.getId()))
                .isInstanceOf(BizException.class)
                .extracting(e -> ((BizException) e).errorCode())
                .isEqualTo(ErrorCode.SITE_NOT_READY);
    }

    @Test
    @DisplayName("READY 发布后：状态 PUBLISHED、版本 +1、产物落到 deploy、出现在网站中心")
    void publishFlow() throws Exception {
        Site site = readySite("夜航星座馆", "数字艺术");

        SiteDtos.SiteView view = sites.publish(OWNER, site.getId());

        assertThat(view.status()).isEqualTo("PUBLISHED");
        assertThat(view.deployVersion()).isEqualTo(1);
        assertThat(view.url()).isEqualTo("/s/" + site.getSlug() + "/");
        assertThat(workspace.deploySiteDir(site.getSlug()).resolve("index.html")).exists();
        assertThat(publicSites()).hasSize(1);

        // 再次发布：版本递增，不产生第二份产物目录
        sites.publish(OWNER, site.getId());
        assertThat(siteMapper.selectById(site.getId()).getDeployVersion()).isEqualTo(2);
    }

    @Test
    @DisplayName("取消公开：状态回 READY、URL 立即失效、从网站中心消失")
    void unpublishFlow() throws Exception {
        Site site = readySite("Forma 空间事务所", "建筑空间");
        sites.publish(OWNER, site.getId());

        SiteDtos.SiteView view = sites.unpublish(OWNER, site.getId());

        assertThat(view.status()).isEqualTo("READY");
        assertThat(workspace.deploySiteDir(site.getSlug())).doesNotExist();
        assertThat(publicSites()).isEmpty();
    }

    @Test
    @DisplayName("管理员强制下线：撤除产物并置 BLOCKED，不进网站中心")
    void forceOfflineFlow() throws Exception {
        Site site = readySite("NOISE 独立电台", "音乐文化");
        sites.publish(OWNER, site.getId());

        sites.forceOffline(site.getId(), "违规内容");

        assertThat(siteMapper.selectById(site.getId()).getStatus())
                .isEqualTo(SiteStatus.BLOCKED);
        assertThat(workspace.deploySiteDir(site.getSlug())).doesNotExist();
        assertThat(publicSites()).isEmpty();
    }

    // ------------------------------------------------------------ 下线原因 / 重新上线申请

    @Test
    @DisplayName("★ 强制下线把原因与时间落到站点上（不只是审计表），作者能直接看到")
    void forceOfflinePersistsReasonAndTime() throws Exception {
        Site site = readySite("山雾咖啡", "咖啡与食物");
        sites.publish(OWNER, site.getId());

        sites.forceOffline(site.getId(), "  违规内容  ");

        Site after = siteMapper.selectById(site.getId());
        assertThat(after.getOfflineReason()).isEqualTo("违规内容");
        assertThat(after.getOfflineAt()).isNotNull();
        // 站点详情（SiteView）里也有同一份 —— 作者不需要去问管理员
        SiteDtos.SiteView view = sites.view(OWNER, site.getId());
        assertThat(view.offlineReason()).isEqualTo("违规内容");
        assertThat(view.offlineAt()).isNotNull();
    }

    @Test
    @DisplayName("★ 发布一个 BLOCKED 站点：报 SITE_BLOCKED，消息里带下线原因（不是「还没生成」）")
    void publishBlockedSiteReportsOfflineReason() throws Exception {
        Site blocked = blockedSite("夜航星座馆", "数字艺术", "含违规内容");

        assertThatThrownBy(() -> sites.publish(OWNER, blocked.getId()))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("已被管理员下线")
                .hasMessageContaining("含违规内容")
                .hasMessageContaining("重新上线申请")
                .extracting(e -> ((BizException) e).errorCode())
                .isEqualTo(ErrorCode.SITE_BLOCKED);
    }

    @Test
    @DisplayName("★ 下线时没填原因：消息里写「未填写」，不编造理由")
    void blockedWithoutReasonSaysNotFilled() throws Exception {
        Site blocked = blockedSite("纸间书店", "阅读出版", null);

        assertThatThrownBy(() -> sites.publish(OWNER, blocked.getId()))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("原因：未填写")
                .extracting(e -> ((BizException) e).errorCode())
                .isEqualTo(ErrorCode.SITE_BLOCKED);
    }

    @Test
    @DisplayName("★ 申请重新上线：记下申请时间与说明，站点仍然是 BLOCKED（等审批）")
    void requestRepublishOnBlockedSite() throws Exception {
        Site blocked = blockedSite("森野花房", "生活方式", "图片侵权");

        SiteDtos.SiteView view = sites.requestRepublish(OWNER, blocked.getId(), " 已删除侵权图片 ");

        assertThat(view.status()).isEqualTo("BLOCKED");
        assertThat(view.republishRequestedAt()).isNotNull();
        assertThat(view.republishNote()).isEqualTo("已删除侵权图片");
        assertThat(view.offlineReason()).isEqualTo("图片侵权");
        // 库里也落下去了
        assertThat(siteMapper.selectById(blocked.getId()).getRepublishRequestedAt()).isNotNull();
    }

    @Test
    @DisplayName("重复申请：409（SITE_REPUBLISH_PENDING）")
    void duplicateRepublishRequestConflicts() throws Exception {
        Site blocked = blockedSite("森野花房", "生活方式", "图片侵权");
        sites.requestRepublish(OWNER, blocked.getId(), null);

        assertThatThrownBy(() -> sites.requestRepublish(OWNER, blocked.getId(), "再来一次"))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("已经提交过申请")
                .extracting(e -> ((BizException) e).errorCode())
                .isEqualTo(ErrorCode.SITE_REPUBLISH_PENDING);
    }

    @Test
    @DisplayName("没被下线的站点申请重新上线：409（SITE_REPUBLISH_NOT_BLOCKED）")
    void republishRequestOnHealthySiteConflicts() throws Exception {
        Site ready = readySite("Forma 空间事务所", "建筑空间");

        assertThatThrownBy(() -> sites.requestRepublish(OWNER, ready.getId(), null))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("不需要申请")
                .extracting(e -> ((BizException) e).errorCode())
                .isEqualTo(ErrorCode.SITE_REPUBLISH_NOT_BLOCKED);
    }

    @Test
    @DisplayName("别人的站点不能替他申请：403（明确拒绝，不是 404）")
    void republishRequestForOthersSiteIsForbidden() throws Exception {
        Site blocked = blockedSite("森野花房", "生活方式", "图片侵权");

        assertThatThrownBy(() -> sites.requestRepublish("u_other", blocked.getId(), "我来申请"))
                .isInstanceOf(BizException.class)
                .extracting(e -> ((BizException) e).errorCode())
                .isEqualTo(ErrorCode.FORBIDDEN);
    }

    // ------------------------------------------------------------ 撤回重新上线申请

    @Test
    @DisplayName("★ 撤回申请：申请时间与说明清空、站点仍然 BLOCKED、下线原因不动")
    void withdrawRepublishRequestClearsPendingRequest() throws Exception {
        Site blocked = blockedSite("森野花房", "生活方式", "图片侵权");
        sites.requestRepublish(OWNER, blocked.getId(), "已删除侵权图片");

        SiteDtos.SiteView view = sites.withdrawRepublishRequest(OWNER, blocked.getId());

        assertThat(view.status()).isEqualTo("BLOCKED");
        assertThat(view.republishRequestedAt()).isNull();
        assertThat(view.republishNote()).isNull();
        // 撤回不是解封：下线原因与时间都还在
        assertThat(view.offlineReason()).isEqualTo("图片侵权");
        assertThat(view.offlineAt()).isNotNull();

        // 库里真的写成了 NULL —— 实体置 null + updateById 是写不进去的（NOT_NULL 策略）
        Site after = siteMapper.selectById(blocked.getId());
        assertThat(after.getRepublishRequestedAt()).isNull();
        assertThat(after.getRepublishNote()).isNull();
        assertThat(after.getStatus()).isEqualTo(SiteStatus.BLOCKED);
        // 管理员的审核队列里也没有它了
        assertThat(pendingRepublish()).isEmpty();
    }

    @Test
    @DisplayName("没提交过申请就撤回：409（SITE_NO_REPUBLISH_REQUEST）")
    void withdrawWithoutPendingRequestConflicts() throws Exception {
        Site blocked = blockedSite("纸间书店", "阅读出版", "图片侵权");

        assertThatThrownBy(() -> sites.withdrawRepublishRequest(OWNER, blocked.getId()))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("没有待处理的重新上线申请")
                .extracting(e -> ((BizException) e).errorCode())
                .isEqualTo(ErrorCode.SITE_NO_REPUBLISH_REQUEST);
    }

    @Test
    @DisplayName("重复撤回：第二次 409（申请已经撤掉，没有可撤的东西）")
    void withdrawTwiceConflicts() throws Exception {
        Site blocked = blockedSite("夜航星座馆", "数字艺术", "违规内容");
        sites.requestRepublish(OWNER, blocked.getId(), "已整改");
        sites.withdrawRepublishRequest(OWNER, blocked.getId());

        assertThatThrownBy(() -> sites.withdrawRepublishRequest(OWNER, blocked.getId()))
                .isInstanceOf(BizException.class)
                .extracting(e -> ((BizException) e).errorCode())
                .isEqualTo(ErrorCode.SITE_NO_REPUBLISH_REQUEST);
    }

    @Test
    @DisplayName("别人的站点不能替他撤回：403（与提交申请同一个口径）")
    void withdrawForOthersSiteIsForbidden() throws Exception {
        Site blocked = blockedSite("森野花房", "生活方式", "图片侵权");
        sites.requestRepublish(OWNER, blocked.getId(), "已整改");

        assertThatThrownBy(() -> sites.withdrawRepublishRequest("u_other", blocked.getId()))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("只能撤回自己站点")
                .extracting(e -> ((BizException) e).errorCode())
                .isEqualTo(ErrorCode.FORBIDDEN);

        // 别人的撤回失败了，申请原样保留
        assertThat(siteMapper.selectById(blocked.getId()).getRepublishRequestedAt()).isNotNull();
    }

    @Test
    @DisplayName("★ 撤回之后可以重新提交申请（规则是「先撤回再申请」，不允许覆盖）")
    void republishRequestCanBeSubmittedAgainAfterWithdraw() throws Exception {
        Site blocked = blockedSite("NO LOOP 工作室", "个人作品", "图片侵权");
        sites.requestRepublish(OWNER, blocked.getId(), "第一版说明");
        sites.withdrawRepublishRequest(OWNER, blocked.getId());

        SiteDtos.SiteView again = sites.requestRepublish(OWNER, blocked.getId(), "改好了，再申请一次");

        assertThat(again.status()).isEqualTo("BLOCKED");
        assertThat(again.republishRequestedAt()).isNotNull();
        assertThat(again.republishNote()).isEqualTo("改好了，再申请一次");
        assertThat(pendingRepublish()).extracting(Site::getId)
                .containsExactly(blocked.getId());
    }

    @Test
    @DisplayName("★ 同意重新上线：重新发布成功、状态 PUBLISHED、四个下线/申请字段全部清空")
    void approveRepublishRestoresPublishedSite() throws Exception {
        Site blocked = blockedSite("NOISE 独立电台", "音乐文化", "违规内容");
        sites.requestRepublish(OWNER, blocked.getId(), "已整改");

        Site approved = sites.approveRepublish(blocked.getId());

        assertThat(approved.getStatus()).isEqualTo(SiteStatus.PUBLISHED);
        assertThat(approved.getOfflineReason()).isNull();
        assertThat(approved.getOfflineAt()).isNull();
        assertThat(approved.getRepublishRequestedAt()).isNull();
        assertThat(approved.getRepublishNote()).isNull();
        // 产物真的回到公开目录，网站中心里能看到了
        assertThat(workspace.deploySiteDir(blocked.getSlug()).resolve("index.html")).exists();
        assertThat(publicSites()).extracting(SiteDtos.PublicSiteView::id)
                .contains(blocked.getId());
    }

    @Test
    @DisplayName("★ 同意时产物缺失：保持 BLOCKED，下线原因与申请都还在（可修好再申请）")
    void approveRepublishKeepsBlockedWhenArtifactMissing() throws Exception {
        Site blocked = blockedSite("夜航星座馆", "数字艺术", "违规内容");
        sites.requestRepublish(OWNER, blocked.getId(), "已整改");
        Files.delete(workspace.publicDir(blocked.getId()).resolve("index.html"));

        assertThatThrownBy(() -> sites.approveRepublish(blocked.getId()))
                .isInstanceOf(BizException.class)
                .extracting(e -> ((BizException) e).errorCode())
                .isEqualTo(ErrorCode.ARTIFACT_INVALID);

        Site after = siteMapper.selectById(blocked.getId());
        assertThat(after.getStatus()).isEqualTo(SiteStatus.BLOCKED);
        assertThat(after.getOfflineReason()).isEqualTo("违规内容");
        assertThat(after.getRepublishRequestedAt()).isNotNull();
    }

    @Test
    @DisplayName("★ 驳回重新上线：站点仍 BLOCKED，offline_reason 被新理由覆盖，申请清空")
    void rejectRepublishOverwritesReasonAndClearsRequest() throws Exception {
        Site blocked = blockedSite("纸间书店", "阅读出版", "图片侵权");
        sites.requestRepublish(OWNER, blocked.getId(), "已删除侵权图片");

        Site rejected = sites.rejectRepublish(blocked.getId(), "仍有侵权内容，请再检查一遍");

        assertThat(rejected.getStatus()).isEqualTo(SiteStatus.BLOCKED);
        assertThat(rejected.getOfflineReason()).isEqualTo("仍有侵权内容，请再检查一遍");
        assertThat(rejected.getRepublishRequestedAt()).isNull();
        assertThat(rejected.getRepublishNote()).isNull();
        // 下线时间不被驳回改动：那还是"被下线"的那一刻
        assertThat(rejected.getOfflineAt()).isNotNull();
    }

    @Test
    @DisplayName("驳回理由必填：空白理由报 PARAM_INVALID")
    void rejectRepublishRequiresReason() throws Exception {
        Site blocked = blockedSite("纸间书店", "阅读出版", "图片侵权");

        assertThatThrownBy(() -> sites.rejectRepublish(blocked.getId(), "   "))
                .isInstanceOf(BizException.class)
                .extracting(e -> ((BizException) e).errorCode())
                .isEqualTo(ErrorCode.PARAM_INVALID);
    }

    @Test
    @DisplayName("★ 待审核队列：只列申请过的站点，先申请的先处理")
    void pendingQueueOrder() throws Exception {
        User big = owner(5);
        Site first = blockedSite(big, "站点一", "生活方式", "违规 A");
        Site second = blockedSite(big, "站点二", "阅读出版", "违规 B");
        blockedSite(big, "站点三", "建筑空间", "没申请过");

        sites.requestRepublish(OWNER, second.getId(), "B 已整改");
        sites.requestRepublish(OWNER, first.getId(), "A 已整改");

        assertThat(pendingRepublish()).extracting(Site::getId)
                .containsExactly(second.getId(), first.getId());
    }

    @Test
    @DisplayName("★ 再次被下线会清掉上一轮的申请（新的下线决定覆盖旧申请）")
    void forceOfflineClearsPendingRequest() throws Exception {
        Site blocked = blockedSite("森野花房", "生活方式", "图片侵权");
        sites.requestRepublish(OWNER, blocked.getId(), "已整改");
        assertThat(siteMapper.selectById(blocked.getId()).getRepublishRequestedAt()).isNotNull();

        sites.forceOffline(blocked.getId(), "又出现侵权内容");

        Site after = siteMapper.selectById(blocked.getId());
        assertThat(after.getOfflineReason()).isEqualTo("又出现侵权内容");
        assertThat(after.getRepublishRequestedAt()).isNull();
        assertThat(after.getRepublishNote()).isNull();
        assertThat(pendingRepublish()).isEmpty();
    }

    @Test
    @DisplayName("别人的站点：读 / 改 / 删 / 发布 全部 404，不泄漏存在性")
    void ownershipIsEnforced() {
        Site site = create("森野花房", "生活方式", "PRIVATE");

        assertThatThrownBy(() -> sites.owned("u_other", site.getId()))
                .isInstanceOf(BizException.class)
                .extracting(e -> ((BizException) e).errorCode())
                .isEqualTo(ErrorCode.SITE_NOT_FOUND);
    }

    @Test
    @DisplayName("同名校站分配不同 slug")
    void slugIsUnique() {
        Site first = create("同一名字", "生活方式", "PRIVATE");
        Site second = create("同一名字", "生活方式", "PRIVATE");

        assertThat(first.getSlug()).isNotEqualTo(second.getSlug());
        assertThat(second.getSlug()).startsWith(first.getSlug() + "-");
    }

    @Test
    @DisplayName("软删除后不再出现在列表里，且不可再访问")
    void softDeletedIsHidden() {
        Site site = create("纸间书店", "阅读出版", "PRIVATE");
        sites.delete(OWNER, site.getId());

        assertThat(sites.listOwned(OWNER)).isEmpty();
        assertThatThrownBy(() -> sites.owned(OWNER, site.getId()))
                .isInstanceOf(BizException.class);
    }

    // ------------------------------------------------------------ 访问统计

    @Test
    @DisplayName("★ 访问计数：已公开站点按 slug 累加，未公开 / 已删除的不计")
    void registerVisitBySlug() throws Exception {
        Site published = readySite("夜航星座馆", "数字艺术");
        sites.publish(OWNER, published.getId());

        Site draft = create("还在草稿里", "生活方式", "PRIVATE");

        sites.registerVisitBySlug(published.getSlug());
        sites.registerVisitBySlug(published.getSlug());

        assertThat(siteMapper.selectById(published.getId()).getVisits()).isEqualTo(2);
        // 草稿不是公开站点，再多访问也不计数
        sites.registerVisitBySlug(draft.getSlug());
        assertThat(siteMapper.selectById(draft.getId()).getVisits()).isZero();
        // slug 不存在：静默忽略，不抛异常
        sites.registerVisitBySlug("no-such-site");
        sites.registerVisitBySlug(null);
        sites.registerVisitBySlug("  ");
    }

    @Test
    @DisplayName("★ 已删除的站点不再计数（soft delete 后 slug 仍被占用）")
    void registerVisitIgnoresDeletedSite() throws Exception {
        Site site = readySite("纸间书店", "阅读出版");
        sites.publish(OWNER, site.getId());
        sites.delete(OWNER, site.getId());

        sites.registerVisitBySlug(site.getSlug());

        assertThat(siteMapper.selectById(site.getId()).getVisits()).isZero();
    }

    @Test
    @DisplayName("访问计数不动 updated_at（被访问不是「站点被改动」）")
    void visitDoesNotTouchUpdatedAt() throws Exception {
        Site site = readySite("森野花房", "生活方式");
        sites.publish(OWNER, site.getId());
        java.time.Instant before = siteMapper.selectById(site.getId()).getUpdatedAt();

        sites.registerVisitBySlug(site.getSlug());

        Site after = siteMapper.selectById(site.getId());
        assertThat(after.getVisits()).isEqualTo(1);
        assertThat(after.getUpdatedAt()).isEqualTo(before);
    }

    // ------------------------------------------------------------ 访问量排除主人

    @Test
    @DisplayName("★ 主人自己刷新不算访问量；别人 / 匿名访问照常 +1")
    void visitExcludesOwnerOnly() throws Exception {
        Site site = readySite("夜航星座馆", "数字艺术");
        sites.publish(OWNER, site.getId());

        // 主人自己来了三次：一次都不算
        sites.registerVisitBySlug(site.getSlug(), OWNER);
        sites.registerVisitBySlug(site.getSlug(), OWNER);
        sites.registerVisitBySlug(site.getSlug(), OWNER);
        assertThat(siteMapper.selectById(site.getId()).getVisits()).isZero();

        // 别的登录用户：算
        sites.registerVisitBySlug(site.getSlug(), "u_other");
        assertThat(siteMapper.selectById(site.getId()).getVisits()).isEqualTo(1);

        // 匿名（没有登录）：算
        sites.registerVisitBySlug(site.getSlug(), null);
        assertThat(siteMapper.selectById(site.getId()).getVisits()).isEqualTo(2);
    }

    @Test
    @DisplayName("★ 管理员访问别人的站点照常计数：只排除「主人」，不排除「管理员」")
    void visitCountsAdminOnSomeoneElsesSite() throws Exception {
        Site site = readySite("森野花房", "生活方式");
        sites.publish(OWNER, site.getId());

        sites.registerVisitBySlug(site.getSlug(), "u_admin");

        assertThat(siteMapper.selectById(site.getId()).getVisits()).isEqualTo(1);
    }

    @Test
    @DisplayName("版本回滚生成新提交，历史不丢")
    void rollbackKeepsHistory() throws Exception {        Site site = create("森野花房", "生活方式", "PRIVATE");
        SiteVersionService versions = new SiteVersionService(workspace, props);

        // 建站本身不写任何内容，第一版由模型产出 —— 这里手工模拟两次模型落盘
        Files.writeString(workspace.publicDir(site.getId()).resolve("index.html"), "<html>v1</html>");
        String v1 = versions.commitAll(site.getId(), "first");

        Files.writeString(workspace.publicDir(site.getId()).resolve("index.html"), "<html>v2</html>");
        versions.commitAll(site.getId(), "second");

        var afterRollback = sites.rollback(OWNER, site.getId(), v1);

        assertThat(afterRollback).hasSize(3);
        assertThat(Files.readString(workspace.publicDir(site.getId()).resolve("index.html")))
                .doesNotContain("v2");
    }
}
