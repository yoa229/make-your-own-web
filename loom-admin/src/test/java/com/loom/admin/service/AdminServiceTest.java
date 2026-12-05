package com.loom.admin.service;

import com.loom.admin.AdminTestApplication;
import com.loom.admin.dto.AdminDtos;
import com.loom.admin.model.AdminAuditLog;
import com.loom.admin.repository.AuditLogMapper;
import com.loom.common.api.BizException;
import com.loom.common.api.ErrorCode;
import com.loom.common.api.PageQuery;
import com.loom.common.workspace.WorkspaceStore;
import com.loom.site.model.Site;
import com.loom.site.model.SiteStatus;
import com.loom.site.repository.SiteMapper;
import com.loom.site.service.SiteService;
import com.loom.user.model.Role;
import com.loom.user.model.User;
import com.loom.user.service.UserService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.transaction.annotation.Transactional;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 管理动作的集成测试。
 *
 * <p>迁移前每个仓储都是手工 {@code new} 出来的 JSON 文件；现在整套 Service 都从
 * 真实 Spring 上下文拿，打真实 MySQL（{@code loom_test}）。
 * {@code @Transactional} 让每个用例结束时回滚，用例之间互不干扰、库里不留数据。
 */
@SpringBootTest(classes = AdminTestApplication.class)
@Transactional
class AdminServiceTest {

    @Autowired
    private AdminService admin;

    @Autowired
    private UserService userService;

    @Autowired
    private SiteService siteService;

    @Autowired
    private SiteMapper siteMapper;

    @Autowired
    private AuditLogMapper auditMapper;

    @Autowired
    private WorkspaceStore workspace;

    private User admin1;
    private User victim;

    @BeforeEach
    void setUp() {
        admin1 = userService.create("admin@loom.local", "loom123456", "站长", Role.ADMIN, 2);
        victim = userService.create("bad@loom.local", "loom123456", "捣乱的人", Role.USER, 2);
    }

    @Test
    @DisplayName("★ 概览只给数字：用户列表已经挪到 /api/admin/users，不再塞进概览")
    void overview() {
        AdminDtos.OverviewView view = admin.overview();

        assertThat(view.users()).isEqualTo(2);
        assertThat(view.sites()).isZero();
        assertThat(view.publicSites()).isZero();
        // 用户列表独立分页（口径与概览的 users 相同，但不跟着概览一起拉全表）
        var users = admin.users(PageQuery.of(0, 20));
        assertThat(users.total()).isEqualTo(2);
        assertThat(users.items()).hasSize(2);
    }

    @Test
    @DisplayName("封禁用户：状态翻转、会话版本递增（立刻踢下线）、留下审计")
    void suspendUser() {
        int before = victim.getSessionVersion();

        AdminDtos.ActionResultView result = admin.setSuspended(admin1, victim.getId(), true, "发布垃圾内容");

        assertThat(result.ok()).isTrue();
        User after = userService.requireById(victim.getId());
        assertThat(after.isSuspended()).isTrue();
        assertThat(after.getSessionVersion()).isEqualTo(before + 1);

        var logs = admin.auditLogs(PageQuery.of(0, 10)).items();
        assertThat(logs).hasSize(1);
        assertThat(logs.get(0).action()).isEqualTo(AdminAuditLog.ACTION_SUSPEND_USER);
        assertThat(logs.get(0).targetLabel()).isEqualTo("bad@loom.local");
        assertThat(logs.get(0).reason()).isEqualTo("发布垃圾内容");
        assertThat(logs.get(0).actorName()).isEqualTo("站长");
    }

    @Test
    @DisplayName("解封用户也留审计")
    void unsuspendUser() {
        admin.setSuspended(admin1, victim.getId(), true, "先封");
        admin.setSuspended(admin1, victim.getId(), false, "申诉通过");

        assertThat(userService.requireById(victim.getId()).isSuspended()).isFalse();
        assertThat(admin.auditLogs(PageQuery.of(0, 10)).items())
                .extracting(AdminDtos.AuditView::action)
                .containsExactly("UNSUSPEND_USER", AdminAuditLog.ACTION_SUSPEND_USER);
    }

    @Test
    @DisplayName("强制下线只递增会话版本，不改变封禁状态")
    void forceLogout() {
        admin.forceLogout(admin1, victim.getId(), "疑似被盗号");

        User after = userService.requireById(victim.getId());
        assertThat(after.isSuspended()).isFalse();
        assertThat(after.getSessionVersion()).isEqualTo(1);
        assertThat(admin.auditLogs(PageQuery.of(0, 10)).items().get(0).action())
                .isEqualTo(AdminAuditLog.ACTION_FORCE_LOGOUT);
    }

    @Test
    @DisplayName("用户不存在时报 USER_NOT_FOUND")
    void unknownUser() {
        assertThatThrownBy(() -> admin.forceLogout(admin1, "u_nope", "x"))
                .isInstanceOf(BizException.class)
                .extracting(e -> ((BizException) e).errorCode())
                .isEqualTo(ErrorCode.USER_NOT_FOUND);
    }

    @Test
    @DisplayName("站点强制下线：状态 BLOCKED、产物撤除、留审计")
    void offlineSite() throws Exception {
        Site site = createSite();
        site.setStatus(SiteStatus.READY);
        siteMapper.updateById(site);
        siteService.publish(victim.getId(), site.getId());
        assertThat(siteMapper.selectById(site.getId()).getStatus())
                .isEqualTo(SiteStatus.PUBLISHED);

        admin.offlineSite(admin1, site.getId(), "违规内容");

        assertThat(siteMapper.selectById(site.getId()).getStatus())
                .isEqualTo(SiteStatus.BLOCKED);
        assertThat(siteService.center(PageQuery.of(0, 20), null, null).items()).isEmpty();
        var logs = admin.auditLogs(PageQuery.of(0, 10)).items();
        assertThat(logs.get(0).action()).isEqualTo(AdminAuditLog.ACTION_OFFLINE_SITE);
        assertThat(logs.get(0).targetType()).isEqualTo("SITE");
        assertThat(logs.get(0).reason()).isEqualTo("违规内容");
    }

    @Test
    @DisplayName("★ 强制下线的原因不只在审计表里，也落到站点上（作者看得到）")
    void offlineSitePersistsReasonOnSite() throws Exception {
        Site site = createSite();
        site.setStatus(SiteStatus.READY);
        siteMapper.updateById(site);

        admin.offlineSite(admin1, site.getId(), "违规内容");

        Site after = siteMapper.selectById(site.getId());
        assertThat(after.getOfflineReason()).isEqualTo("违规内容");
        assertThat(after.getOfflineAt()).isNotNull();
    }

    // ------------------------------------------------------------ 重新上线审批

    @Test
    @DisplayName("★ 待审核队列：只列申请过的站点，带主人昵称 / 下线原因 / 申请说明")
    void pendingRepublishListsOnlyRequestedSites() throws Exception {
        Site requested = block(victim, "site_req01", "test-req", "违规内容");
        siteService.requestRepublish(victim.getId(), requested.getId(), "已经整改");
        Site notRequested = block(victim, "site_req02", "test-req2", "另一个原因");

        var pending = admin.pendingRepublish(PageQuery.of(0, 20)).items();

        assertThat(pending).hasSize(1);
        var row = pending.get(0);
        assertThat(row.siteId()).isEqualTo(requested.getId());
        assertThat(row.name()).isEqualTo("测试站点");
        assertThat(row.slug()).isEqualTo("test-req");
        assertThat(row.ownerNickname()).isEqualTo("捣乱的人");
        assertThat(row.offlineReason()).isEqualTo("违规内容");
        assertThat(row.offlineAt()).isNotNull();
        assertThat(row.republishRequestedAt()).isNotNull();
        assertThat(row.republishNote()).isEqualTo("已经整改");
        // 没申请的站点不在队列里
        assertThat(pending).extracting(AdminDtos.PendingRepublishView::siteId)
                .doesNotContain(notRequested.getId());
    }

    @Test
    @DisplayName("★ 同意重新上线：站点回到 PUBLISHED、下线/申请字段清空、留审计")
    void approveRepublish() throws Exception {
        Site site = block(victim, "site_ok01", "test-ok", "违规内容");
        siteService.requestRepublish(victim.getId(), site.getId(), "已经整改");

        var view = admin.approveRepublish(admin1, site.getId());

        assertThat(view.status()).isEqualTo("PUBLISHED");
        assertThat(view.offlineReason()).isNull();
        assertThat(view.offlineAt()).isNull();
        assertThat(view.republishRequestedAt()).isNull();
        assertThat(view.republishNote()).isNull();
        assertThat(admin.pendingRepublish(PageQuery.of(0, 20)).items()).isEmpty();

        var logs = admin.auditLogs(PageQuery.of(0, 10)).items();
        assertThat(logs.get(0).action()).isEqualTo(AdminAuditLog.ACTION_APPROVE_REPUBLISH);
        assertThat(logs.get(0).targetId()).isEqualTo(site.getId());
        assertThat(logs.get(0).targetType()).isEqualTo("SITE");
    }

    @Test
    @DisplayName("★ 驳回重新上线：站点仍 BLOCKED、理由覆盖下来、申请清空、留审计")
    void rejectRepublish() throws Exception {
        Site site = block(victim, "site_no01", "test-no", "违规内容");
        siteService.requestRepublish(victim.getId(), site.getId(), "已经整改");

        var view = admin.rejectRepublish(admin1, site.getId(), "还是不行，请再检查");

        assertThat(view.status()).isEqualTo("BLOCKED");
        assertThat(view.offlineReason()).isEqualTo("还是不行，请再检查");
        assertThat(view.republishRequestedAt()).isNull();
        assertThat(view.republishNote()).isNull();
        assertThat(admin.pendingRepublish(PageQuery.of(0, 20)).items()).isEmpty();

        var logs = admin.auditLogs(PageQuery.of(0, 10)).items();
        assertThat(logs.get(0).action()).isEqualTo(AdminAuditLog.ACTION_REJECT_REPUBLISH);
        assertThat(logs.get(0).reason()).isEqualTo("还是不行，请再检查");
    }

    @Test
    @DisplayName("审批一个没被下线的站点：409（SITE_REPUBLISH_NOT_BLOCKED）")
    void approveHealthySiteConflicts() throws Exception {
        Site site = createSite();

        assertThatThrownBy(() -> admin.approveRepublish(admin1, site.getId()))
                .isInstanceOf(BizException.class)
                .extracting(e -> ((BizException) e).errorCode())
                .isEqualTo(ErrorCode.SITE_REPUBLISH_NOT_BLOCKED);
    }

    /** 造一个已公开、随后被管理员下线的站点 */
    private Site block(User owner, String siteId, String slug, String reason) throws Exception {
        Site site = new Site();
        site.setId(siteId);
        site.setOwnerId(owner.getId());
        site.setName("测试站点");
        site.setSlug(slug);
        site.setStatus(SiteStatus.DRAFT);
        siteMapper.insert(site);

        Path publicDir = workspace.publicDir(siteId);
        Files.createDirectories(publicDir);
        Files.writeString(publicDir.resolve("index.html"), "<html>ok</html>");

        site.setStatus(SiteStatus.READY);
        siteMapper.updateById(site);
        siteService.publish(owner.getId(), siteId);
        admin.offlineSite(admin1, siteId, reason);
        return siteMapper.selectById(siteId);
    }

    @Test
    @DisplayName("审计按时间倒序，最多返回 limit 条")
    void auditIsNewestFirstAndLimited() {
        admin.forceLogout(admin1, victim.getId(), "1");
        admin.forceLogout(admin1, victim.getId(), "2");
        admin.forceLogout(admin1, victim.getId(), "3");

        var logs = admin.auditLogs(PageQuery.of(0, 2)).items();

        assertThat(logs).hasSize(2);
        assertThat(logs.get(0).reason()).isEqualTo("3");
        assertThat(logs.get(1).reason()).isEqualTo("2");
    }

    /**
     * 迁移前的断言是"落盘后重启仍在"（新建一个仓储实例读文件）。
     * <p>换到数据库后这件事就是"重新查表"：审计表只追加，没有任何修改/删除入口。
     */
    @Test
    @DisplayName("审计只追加：没有任何修改或删除入口，查表仍在")
    void auditPersists() {
        admin.forceLogout(admin1, victim.getId(), "留痕");

        assertThat(auditMapper.selectCount(null)).isEqualTo(1);
    }

    // ------------------------------------------------------------ 分页

    @Test
    @DisplayName("★ 用户列表分页：total 是全量用户数，一页只给 size 行；越界页是空页，不报错")
    void usersArePaged() {
        userService.create("second@loom.local", "loom123456", "第二个人", Role.USER, 2);
        userService.create("third@loom.local", "loom123456", "第三个人", Role.USER, 2);

        var firstPage = admin.users(PageQuery.of(0, 2));

        assertThat(firstPage.total()).isEqualTo(4);  // setUp 的 2 个 + 这里的 2 个
        assertThat(firstPage.items()).hasSize(2);
        assertThat(firstPage.pages()).isEqualTo(2);
        assertThat(firstPage.page()).isZero();
        assertThat(firstPage.size()).isEqualTo(2);

        var beyond = admin.users(PageQuery.of(10, 2));
        assertThat(beyond.items()).isEmpty();
        assertThat(beyond.total()).isEqualTo(4);
    }

    @Test
    @DisplayName("★ 审计分页：total 是全部条数、按时间倒序分页；越界页空而不报错")
    void auditIsPaged() {
        for (int i = 1; i <= 5; i++) {
            admin.forceLogout(admin1, victim.getId(), "原因" + i);
        }

        var firstPage = admin.auditLogs(PageQuery.of(0, 2));
        assertThat(firstPage.total()).isEqualTo(5);
        assertThat(firstPage.pages()).isEqualTo(3);
        assertThat(firstPage.items()).extracting(AdminDtos.AuditView::reason)
                .containsExactly("原因5", "原因4");

        var lastPage = admin.auditLogs(PageQuery.of(2, 2));
        assertThat(lastPage.items()).extracting(AdminDtos.AuditView::reason)
                .containsExactly("原因1");

        var beyond = admin.auditLogs(PageQuery.of(99, 2));
        assertThat(beyond.items()).isEmpty();
        assertThat(beyond.total()).isEqualTo(5);
    }

    @Test
    @DisplayName("★ 待审核队列分页：先申请先处理，total 是队列长度")
    void pendingRepublishIsPaged() throws Exception {
        User big = userService.create("many@loom.local", "loom123456", "多站作者", Role.USER, 5);
        Site first = block(big, "site_pq01", "pq-a", "原因 A");
        Site second = block(big, "site_pq02", "pq-b", "原因 B");
        Site third = block(big, "site_pq03", "pq-c", "原因 C");

        // 申请顺序：C → A → B（队列按申请时间升序，不看站点创建顺序）
        siteService.requestRepublish(big.getId(), third.getId(), "C 已整改");
        siteService.requestRepublish(big.getId(), first.getId(), "A 已整改");
        siteService.requestRepublish(big.getId(), second.getId(), "B 已整改");

        var firstPage = admin.pendingRepublish(PageQuery.of(0, 2));
        assertThat(firstPage.total()).isEqualTo(3);
        assertThat(firstPage.pages()).isEqualTo(2);
        assertThat(firstPage.items()).extracting(AdminDtos.PendingRepublishView::siteId)
                .containsExactly(third.getId(), first.getId());

        var secondPage = admin.pendingRepublish(PageQuery.of(1, 2));
        assertThat(secondPage.items()).extracting(AdminDtos.PendingRepublishView::siteId)
                .containsExactly(second.getId());
    }

    private Site createSite() throws Exception {
        Site site = new Site();
        site.setId("site_test01");
        site.setOwnerId(victim.getId());
        site.setName("测试站点");
        site.setSlug("test-site");
        site.setStatus(SiteStatus.DRAFT);
        siteMapper.insert(site);

        // 发布需要产物存在，否则产物校验会先拒绝
        Path publicDir = workspace.publicDir(site.getId());
        Files.createDirectories(publicDir);
        Files.writeString(publicDir.resolve("index.html"), "<html>ok</html>");
        return site;
    }
}
