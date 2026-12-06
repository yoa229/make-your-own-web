package com.loom.admin.service;

import com.loom.admin.AdminTestApplication;
import com.loom.admin.dto.AdminDtos;
import com.loom.admin.model.AdminAuditLog;
import com.loom.admin.repository.AuditLogMapper;
import com.loom.agent.model.ChatMessage;
import com.loom.agent.model.ChatSession;
import com.loom.agent.model.RunStatus;
import com.loom.agent.model.ToolEvent;
import com.loom.agent.repository.MessageMapper;
import com.loom.agent.repository.SessionMapper;
import com.loom.agent.service.SessionService;
import com.loom.common.api.BizException;
import com.loom.common.api.ErrorCode;
import com.loom.common.api.PageQuery;
import com.loom.site.model.Site;
import com.loom.site.model.SiteStatus;
import com.loom.site.repository.SiteMapper;
import com.loom.user.model.Role;
import com.loom.user.model.User;
import com.loom.user.repository.UserMapper;
import com.loom.user.service.UserService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 管理员「管理某一个用户」的三件新能力：
 * <ol>
 *   <li>{@code PATCH /api/admin/users/{id}} —— 改站点上限 / 昵称（{@link AdminService#updateUser}）；</li>
 *   <li>{@code GET /api/admin/users/{id}/sites} —— 他名下有哪些站点，<b>含软删除的</b>；</li>
 *   <li>{@code GET /api/admin/users/{id}/sessions} + {@code GET /api/admin/sessions/{id}/messages}
 *       —— 他的会话与对话内容。</li>
 * </ol>
 *
 * <p>和 {@code AdminServiceTest} 一样打真实 MySQL（{@code loom_test}），
 * {@code @Transactional} 让每个用例结束回滚。
 *
 * <h3>造数据为什么直接走 Mapper</h3>
 * 上半部分要验的是"管理端怎么读"：站点 / 会话 / 消息的<b>形状与过滤口径</b>。
 * 走 {@code baseMapper.insert} 能精确控制 {@code created_at} / {@code updated_at} / {@code seq}，
 * 而 {@code SiteService#create} / {@code SessionService#create} 会带上建工作区、
 * 目录校验这些与本测试无关的动作（也会把时间戳打乱，排序断言就变得不可靠）。
 */
@SpringBootTest(classes = AdminTestApplication.class)
@Transactional
class AdminUserDetailTest {

    @Autowired
    private AdminService admin;

    @Autowired
    private UserService userService;

    @Autowired
    private UserMapper userMapper;

    @Autowired
    private SiteMapper siteMapper;

    @Autowired
    private SessionMapper sessionMapper;

    @Autowired
    private MessageMapper messageMapper;

    @Autowired
    private SessionService sessionService;

    @Autowired
    private AuditLogMapper auditMapper;

    private User boss;
    private User member;

    @BeforeEach
    void setUp() {
        boss = userService.create("boss@loom.local", "loom123456", "站长", Role.ADMIN, 2);
        member = userService.create("member@loom.local", "loom123456", "普通成员", Role.USER, 2);
    }

    // ------------------------------------------------------------ 改站点上限

    @Test
    @DisplayName("★ 改上限：2 → 5 成功，返回体里带上限，审计记「站点上限 2 → 5」")
    void updateSiteLimit() {
        AdminDtos.AdminUserView view = admin.updateUser(boss, member.getId(),
                new AdminDtos.UpdateUserRequest(5, null, null));

        assertThat(view.siteLimit()).isEqualTo(5);
        assertThat(view.email()).isEqualTo("member@loom.local");
        // 两张数字都要在：管理员改完之后立刻要看"已用 / 上限"
        assertThat(view.siteCount()).isZero();
        assertThat(userMapper.selectById(member.getId()).getSiteLimit()).isEqualTo(5);

        var logs = admin.auditLogs(PageQuery.of(0, 10)).items();
        assertThat(logs).hasSize(1);
        assertThat(logs.get(0).action()).isEqualTo(AdminAuditLog.ACTION_UPDATE_USER);
        assertThat(logs.get(0).targetType()).isEqualTo("USER");
        assertThat(logs.get(0).targetId()).isEqualTo(member.getId());
        assertThat(logs.get(0).targetLabel()).isEqualTo("member@loom.local");
        assertThat(logs.get(0).reason()).isEqualTo("站点上限 2 → 5");
        assertThat(logs.get(0).actorName()).isEqualTo("站长");
    }

    @Test
    @DisplayName("★ 改上限：0 是合法值（冻结建站），不是「没填」")
    void updateSiteLimitToZero() {
        AdminDtos.AdminUserView view = admin.updateUser(boss, member.getId(),
                new AdminDtos.UpdateUserRequest(0, null, null));

        assertThat(view.siteLimit()).isZero();
        assertThat(userMapper.selectById(member.getId()).getSiteLimit()).isZero();
    }

    @Test
    @DisplayName("★ 低于当前站点数被拒：提示「已有 3 个站点」，库里上限一个字节都没动，也不落审计")
    void updateSiteLimitBelowUsageIsRejected() {
        insertSite(member, "site_low1", "low-a", SiteStatus.DRAFT, Instant.now(), null);
        insertSite(member, "site_low2", "low-b", SiteStatus.DRAFT, Instant.now(), null);
        insertSite(member, "site_low3", "low-c", SiteStatus.DRAFT, Instant.now(), null);

        assertThatThrownBy(() -> admin.updateUser(boss, member.getId(),
                new AdminDtos.UpdateUserRequest(2, null, null)))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("已有 3 个站点")
                .hasMessageContaining("上限不能低于它")
                .extracting(e -> ((BizException) e).errorCode())
                .isEqualTo(ErrorCode.PARAM_INVALID);

        assertThat(userMapper.selectById(member.getId()).getSiteLimit()).isEqualTo(2);
        assertThat(auditMapper.selectCount(null)).isZero();
    }

    @Test
    @DisplayName("★ 上限刚好等于已用站点数是允许的（不超额就是合法）")
    void updateSiteLimitEqualToUsageIsAllowed() {
        insertSite(member, "site_eq01", "eq-a", SiteStatus.DRAFT, Instant.now(), null);
        insertSite(member, "site_eq02", "eq-b", SiteStatus.DRAFT, Instant.now(), null);

        AdminDtos.AdminUserView view = admin.updateUser(boss, member.getId(),
                new AdminDtos.UpdateUserRequest(2, null, null));

        assertThat(view.siteLimit()).isEqualTo(2);
        assertThat(view.siteCount()).isEqualTo(2);
    }

    @Test
    @DisplayName("★ 软删除的站点不计入已用数：上限可以压到「剩下几个」")
    void softDeletedSitesDoNotCountAgainstLimit() {
        insertSite(member, "site_sd01", "sd-a", SiteStatus.DRAFT, Instant.now(), null);
        insertSite(member, "site_sd02", "sd-b", SiteStatus.DELETED, Instant.now(), Instant.now());

        // 已用 1（只剩一个没删的），所以上限设成 1 合法
        AdminDtos.AdminUserView view = admin.updateUser(boss, member.getId(),
                new AdminDtos.UpdateUserRequest(1, null, null));

        assertThat(view.siteLimit()).isEqualTo(1);
        assertThat(view.siteCount()).isEqualTo(1);
    }

    @Test
    @DisplayName("★ 非法值被拒：-1 与 1001 都是 400（服务层第二道防线，不信 DTO 校验）")
    void updateSiteLimitOutOfRange() {
        assertThatThrownBy(() -> admin.updateUser(boss, member.getId(),
                new AdminDtos.UpdateUserRequest(-1, null, null)))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("0-1000");

        assertThatThrownBy(() -> admin.updateUser(boss, member.getId(),
                new AdminDtos.UpdateUserRequest(1001, null, null)))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("0-1000");

        assertThat(userMapper.selectById(member.getId()).getSiteLimit()).isEqualTo(2);
        assertThat(auditMapper.selectCount(null)).isZero();
    }

    @Test
    @DisplayName("★ 三样都不传 → 400：一次什么都没改的「更新」不该落一条空审计")
    void updateUserNeedsAtLeastOneField() {
        assertThatThrownBy(() -> admin.updateUser(boss, member.getId(),
                new AdminDtos.UpdateUserRequest(null, null, null)))
                .isInstanceOf(BizException.class)
                .extracting(e -> ((BizException) e).errorCode())
                .isEqualTo(ErrorCode.PARAM_INVALID);

        assertThat(auditMapper.selectCount(null)).isZero();
    }

    @Test
    @DisplayName("改昵称：落库 + 首字母同步 + 审计记「昵称 … → …」")
    void updateNickname() {
        AdminDtos.AdminUserView view = admin.updateUser(boss, member.getId(),
                new AdminDtos.UpdateUserRequest(null, "  阿萝  ", null));

        assertThat(view.nickname()).isEqualTo("阿萝");
        User stored = userMapper.selectById(member.getId());
        assertThat(stored.getNickname()).isEqualTo("阿萝");
        // avatar 用的首字母跟着改（updateProfile 的副作用，这里锁住它）
        assertThat(stored.getInitial()).isEqualTo("阿");
        assertThat(admin.auditLogs(PageQuery.of(0, 10)).items().get(0).reason())
                .isEqualTo("昵称 普通成员 → 阿萝");
    }

    @Test
    @DisplayName("上限与昵称一起改：一条审计，reason 用「，」连接两项")
    void updateBothFieldsInOneAudit() {
        AdminDtos.AdminUserView view = admin.updateUser(boss, member.getId(),
                new AdminDtos.UpdateUserRequest(9, "阿萝", null));

        assertThat(view.siteLimit()).isEqualTo(9);
        assertThat(view.nickname()).isEqualTo("阿萝");

        var logs = admin.auditLogs(PageQuery.of(0, 10)).items();
        assertThat(logs).hasSize(1);
        assertThat(logs.get(0).reason()).isEqualTo("站点上限 2 → 9，昵称 普通成员 → 阿萝");
    }

    @Test
    @DisplayName("★ 可以改自己的上限（不会踢自己下线），但要落审计")
    void updateOwnSiteLimitIsAllowedAndAudited() {
        AdminDtos.AdminUserView view = admin.updateUser(boss, boss.getId(),
                new AdminDtos.UpdateUserRequest(6, null, null));

        assertThat(view.siteLimit()).isEqualTo(6);
        assertThat(userMapper.selectById(boss.getId()).getSiteLimit()).isEqualTo(6);
        // 改上限不碰会话版本：不像重置密码那样把所有人踢下线
        assertThat(userMapper.selectById(boss.getId()).getSessionVersion()).isZero();
        assertThat(admin.auditLogs(PageQuery.of(0, 10)).items()).hasSize(1);
    }

    @Test
    @DisplayName("改一个不存在的用户：404（USER_NOT_FOUND），不落审计")
    void updateUnknownUser() {
        assertThatThrownBy(() -> admin.updateUser(boss, "u_nope",
                new AdminDtos.UpdateUserRequest(5, null, null)))
                .isInstanceOf(BizException.class)
                .extracting(e -> ((BizException) e).errorCode())
                .isEqualTo(ErrorCode.USER_NOT_FOUND);

        assertThat(auditMapper.selectCount(null)).isZero();
    }

    // ------------------------------------------------------------ 某个用户的站点

    @Test
    @DisplayName("★ 站点列表只返回该用户的（两个用户交叉验证），按创建时间倒序")
    void userSitesAreScopedToThatUser() {
        insertSite(member, "site_m01", "member-old", SiteStatus.DRAFT,
                Instant.parse("2026-01-01T00:00:00Z"), null);
        insertSite(member, "site_m02", "member-new", SiteStatus.PUBLISHED,
                Instant.parse("2026-02-01T00:00:00Z"), null);
        insertSite(boss, "site_b01", "boss-one", SiteStatus.DRAFT,
                Instant.parse("2026-03-01T00:00:00Z"), null);

        List<AdminDtos.AdminUserSiteView> sites = admin.userSites(member.getId());

        assertThat(sites).extracting(AdminDtos.AdminUserSiteView::slug)
                .containsExactly("member-new", "member-old");
        // 别人的站点绝不出现
        assertThat(sites).extracting(AdminDtos.AdminUserSiteView::slug)
                .doesNotContain("boss-one");
        assertThat(sites.get(0).status()).isEqualTo("PUBLISHED");
        assertThat(sites.get(0).name()).isEqualTo("站点 member-new");
        assertThat(sites.get(0).deleted()).isFalse();
    }

    @Test
    @DisplayName("★ 含软删除的站点：标记 deleted=true，状态仍是 DELETED（管理员要看全貌）")
    void userSitesIncludeSoftDeleted() {
        insertSite(member, "site_k01", "kept", SiteStatus.READY,
                Instant.parse("2026-01-02T00:00:00Z"), null);
        insertSite(member, "site_k02", "gone", SiteStatus.DELETED,
                Instant.parse("2026-01-01T00:00:00Z"), Instant.parse("2026-01-03T00:00:00Z"));

        List<AdminDtos.AdminUserSiteView> sites = admin.userSites(member.getId());

        assertThat(sites).hasSize(2);
        var gone = sites.stream().filter(AdminDtos.AdminUserSiteView::deleted).toList();
        assertThat(gone).hasSize(1);
        assertThat(gone.get(0).slug()).isEqualTo("gone");
        assertThat(gone.get(0).status()).isEqualTo("DELETED");
        // 未删除的那一条标记必须为 false：前端据此决定给不给「强制下线」
        assertThat(sites.stream().filter(s -> !s.deleted()).toList()).hasSize(1);
    }

    @Test
    @DisplayName("站点列表带上访问量 / 版本 / 分类 / 发布时间，前端不用再查一次")
    void userSitesCarryDisplayFields() {
        Site site = insertSite(member, "site_f01", "fields", SiteStatus.PUBLISHED,
                Instant.parse("2026-01-01T00:00:00Z"), null);
        site.setVisits(42);
        site.setDeployVersion(3);
        site.setCategory("数字艺术");
        site.setPublishedAt(Instant.parse("2026-01-05T00:00:00Z"));
        siteMapper.updateById(site);

        var view = admin.userSites(member.getId()).get(0);

        assertThat(view.visits()).isEqualTo(42);
        assertThat(view.deployVersion()).isEqualTo(3);
        assertThat(view.category()).isEqualTo("数字艺术");
        assertThat(view.publishedAt()).isEqualTo("2026-01-05T00:00:00Z");
        assertThat(view.createdAt()).isEqualTo("2026-01-01T00:00:00Z");
    }

    @Test
    @DisplayName("没站点的用户拿到空数组（不是 404），用户不存在才是 404")
    void userSitesEmptyVersusUnknown() {
        assertThat(admin.userSites(member.getId())).isEmpty();

        assertThatThrownBy(() -> admin.userSites("u_nope"))
                .isInstanceOf(BizException.class)
                .extracting(e -> ((BizException) e).errorCode())
                .isEqualTo(ErrorCode.USER_NOT_FOUND);
    }

    // ------------------------------------------------------------ 某个用户的会话

    @Test
    @DisplayName("★ 会话列表只返回该用户的，按 updated_at 倒序，带消息条数")
    void userSessionsAreScopedAndNewestFirst() {
        insertSession("ses_m1", member, "最早", Instant.parse("2026-01-01T00:00:00Z"));
        insertSession("ses_m2", member, "最新", Instant.parse("2026-03-01T00:00:00Z"));
        insertSession("ses_m3", member, "中间", Instant.parse("2026-02-01T00:00:00Z"));
        insertSession("ses_b1", boss, "别人的", Instant.parse("2026-04-01T00:00:00Z"));

        // ses_m2 有两条消息、ses_m1 一条、ses_m3 没有
        insertMessage("m_a", "ses_m1", 1, ChatMessage.ROLE_USER, "第一句", List.of());
        insertMessage("m_b", "ses_m2", 1, ChatMessage.ROLE_USER, "你好", List.of());
        insertMessage("m_c", "ses_m2", 2, ChatMessage.ROLE_ASSISTANT, "你好呀", List.of());

        List<AdminDtos.AdminSessionView> sessions = admin.userSessions(member.getId());

        assertThat(sessions).extracting(AdminDtos.AdminSessionView::id)
                .containsExactly("ses_m2", "ses_m3", "ses_m1");
        assertThat(sessions).extracting(AdminDtos.AdminSessionView::id)
                .doesNotContain("ses_b1");
        assertThat(sessions.get(0).messageCount()).isEqualTo(2);
        assertThat(sessions.get(1).messageCount()).isZero();   // 没说过话的会话也为 0，不是缺行
        assertThat(sessions.get(2).messageCount()).isEqualTo(1);
        // 会话级累计 token 原样带出（消息级没有这个数，见 AdminMessageView 的说明）
        assertThat(sessions.get(0).title()).isEqualTo("最新");
        assertThat(sessions.get(0).agentId()).isEqualTo("eng_test");
        assertThat(sessions.get(0).modelId()).isEqualTo("model_test");
        assertThat(sessions.get(0).updatedAt()).isEqualTo("2026-03-01T00:00:00Z");
    }

    @Test
    @DisplayName("会话列表：用户不存在 404，没会话的用户拿到空数组")
    void userSessionsEmptyVersusUnknown() {
        assertThat(admin.userSessions(member.getId())).isEmpty();

        assertThatThrownBy(() -> admin.userSessions("u_nope"))
                .isInstanceOf(BizException.class)
                .extracting(e -> ((BizException) e).errorCode())
                .isEqualTo(ErrorCode.USER_NOT_FOUND);
    }

    // ------------------------------------------------------------ 会话内容

    @Test
    @DisplayName("★ 会话消息按 seq 升序（插入顺序无关），工具事件原样带出")
    void sessionMessagesAreOrderedBySeq() {
        insertSession("ses_o1", member, "排序", Instant.parse("2026-01-01T00:00:00Z"));
        List<ToolEvent> events = List.of(
                new ToolEvent("ev_1", ToolEvent.KIND_WRITE, "写入 index.html", "public/index.html",
                        "done", 120));
        // 故意乱序插入：顺序只认 seq，不认插入先后
        insertMessage("m_3", "ses_o1", 3, ChatMessage.ROLE_ASSISTANT, "第三句", events);
        insertMessage("m_1", "ses_o1", 1, ChatMessage.ROLE_USER, "第一句", List.of());
        insertMessage("m_2", "ses_o1", 2, ChatMessage.ROLE_ASSISTANT, "第二句", List.of());

        List<AdminDtos.AdminMessageView> messages = admin.sessionMessages("ses_o1");

        assertThat(messages).extracting(AdminDtos.AdminMessageView::seq).containsExactly(1, 2, 3);
        assertThat(messages).extracting(AdminDtos.AdminMessageView::content)
                .containsExactly("第一句", "第二句", "第三句");
        assertThat(messages.get(0).role()).isEqualTo(ChatMessage.ROLE_USER);
        assertThat(messages.get(2).role()).isEqualTo(ChatMessage.ROLE_ASSISTANT);
        // 工具事件是管理员折叠那一段的依据，必须透传
        assertThat(messages.get(2).events()).hasSize(1);
        assertThat(messages.get(2).events().get(0).title()).isEqualTo("写入 index.html");
        assertThat(messages.get(2).events().get(0).duration()).isEqualTo(120);
        // 没有事件的消息是空数组，不是 null（前端少一个判空）
        assertThat(messages.get(0).events()).isEmpty();
    }

    @Test
    @DisplayName("★ 别人的会话也能读：管理员越权读是设计，不是漏了归属校验")
    void sessionMessagesReadableForSomeoneElsesSession() {
        insertSession("ses_x1", member, "成员的会话", Instant.parse("2026-01-01T00:00:00Z"));
        insertMessage("m_x1", "ses_x1", 1, ChatMessage.ROLE_USER, "只有我能看的话", List.of());

        // boss 不是这个会话的主人，读的仍然是完整内容
        List<AdminDtos.AdminMessageView> messages = admin.sessionMessages("ses_x1");

        assertThat(messages).hasSize(1);
        assertThat(messages.get(0).content()).isEqualTo("只有我能看的话");
    }

    @Test
    @DisplayName("会话不存在：404（SESSION_NOT_FOUND）")
    void sessionMessagesUnknownSession() {
        assertThatThrownBy(() -> admin.sessionMessages("ses_nope"))
                .isInstanceOf(BizException.class)
                .extracting(e -> ((BizException) e).errorCode())
                .isEqualTo(ErrorCode.SESSION_NOT_FOUND);
    }

    // ------------------------------------------------------------ 造数据

    /**
     * 造一个站点。
     *
     * @param deletedAt 非空 = 软删除（同时把状态置成 DELETED，与 {@code SiteService#delete} 一致）
     */
    private Site insertSite(
            User owner, String id, String slug, SiteStatus status, Instant createdAt, Instant deletedAt
    ) {
        Site site = new Site();
        site.setId(id);
        site.setOwnerId(owner.getId());
        site.setName("站点 " + slug);
        site.setSlug(slug);
        site.setCategory("个人作品");
        site.setStatus(status);
        site.setCreatedAt(createdAt);
        site.setUpdatedAt(createdAt);
        site.setDeletedAt(deletedAt);
        siteMapper.insert(site);
        return site;
    }

    private ChatSession insertSession(String id, User owner, String title, Instant updatedAt) {
        ChatSession session = new ChatSession();
        session.setId(id);
        session.setSiteId("site_" + id);
        session.setOwnerId(owner.getId());
        session.setTitle(title);
        session.setAgentId("eng_test");
        session.setModelId("model_test");
        session.setStatus(RunStatus.DONE);
        session.setCreatedAt(updatedAt.minusSeconds(600));
        session.setUpdatedAt(updatedAt);
        session.setTokens(321);
        sessionMapper.insert(session);
        return session;
    }

    private void insertMessage(
            String id, String sessionId, int seq, String role, String content, List<ToolEvent> events
    ) {
        ChatMessage message = new ChatMessage();
        message.setId(id);
        message.setSessionId(sessionId);
        message.setSeq(seq);
        message.setRole(role);
        message.setContent(content);
        message.setEvents(events);
        messageMapper.insert(message);
    }
}
