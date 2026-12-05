package com.loom.admin.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.loom.admin.dto.AdminDtos;
import com.loom.admin.model.AdminAuditLog;
import com.loom.admin.repository.AuditLogMapper;
import com.loom.agent.service.SessionService;
import com.loom.common.api.PageQuery;
import com.loom.common.api.PageResult;
import com.loom.common.util.IdGen;
import com.loom.deploy.model.SiteDeploymentSummary;
import com.loom.deploy.service.DeployService;
import com.loom.site.dto.SiteDtos;
import com.loom.site.model.Site;
import com.loom.site.repository.SiteMapper;
import com.loom.site.service.SiteService;
import com.loom.user.model.User;
import com.loom.user.repository.UserMapper;
import com.loom.user.service.UserService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.HashSet;
import java.util.Set;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.stream.Collectors;

/**
 * 管理动作。每一个会影响到他人账号/站点的操作都<b>必须</b>留下审计记录。
 *
 * <h3>持久层</h3>
 * 审计只有 {@link AdminAuditLog} 实体 + {@link AuditLogMapper} 空接口；
 * 迁移前的 {@code AdminAuditRepository} 已经拆掉，写入与查询都在下面。
 * 「部署记录」是跨模块的只读视图：记录本身归 {@link DeployService}，
 * 站点/主人信息这里直接用 {@link SiteMapper} 读（见 {@link #aliveSites()}）。
 *
 * <h3>事务边界</h3>
 * 所有写操作都加了 {@link Transactional}（封禁、强制下线、站点下线、同意/驳回重新上线申请）：
 * "改状态 + 记审计"要么都成、要么都不成 ——
 * 只落了状态没落审计，等于管理动作没有留痕，比不做还糟。
 */
@Service
public class AdminService {

    private static final Logger log = LoggerFactory.getLogger(AdminService.class);

    private static final String TARGET_USER = "USER";
    private static final String TARGET_SITE = "SITE";

    /** 同意重新上线时写进审计的原因（这个动作没有管理员填写的理由） */
    private static final String SITE_APPROVED_REASON = "同意重新上线申请";

    private final UserService users;
    private final UserMapper userMapper;
    private final SiteService siteService;
    private final SiteMapper siteMapper;
    private final SessionService sessions;
    private final DeployService deploy;
    private final AuditLogMapper audit;

    public AdminService(
            UserService users,
            UserMapper userMapper,
            SiteService siteService,
            SiteMapper siteMapper,
            SessionService sessions,
            DeployService deploy,
            AuditLogMapper audit
    ) {
        this.users = users;
        this.userMapper = userMapper;
        this.siteService = siteService;
        this.siteMapper = siteMapper;
        this.sessions = sessions;
        this.deploy = deploy;
        this.audit = audit;
    }

    // ------------------------------------------------------------ 概览

    /**
     * 概览数字。
     *
     * <p>{@code deployments} 的口径是<b>站点数</b>（"多少个站点有部署记录"），
     * 不是 {@code deployments} 表的记录数（"一共上线了多少次"）：管理端那一块也是按站点
     * 聚合的，列表几行、这个数字就是几。用记录数会得到"列表 2 行、数字 14"——
     * 差的那些正是同一个站点的历史版本和撤除标记，而版本本身归 Git 管。
     *
     * <p>这里<b>不再带用户列表</b>：那是一个会无限增长的列表，已经独立成
     * {@code GET /api/admin/users} 的分页接口。概览只回答"平台有多大"。
     */
    public AdminDtos.OverviewView overview() {
        Instant dayAgo = Instant.now().minusSeconds(86_400);
        return new AdminDtos.OverviewView(
                users.count(), siteService.countAll(), sessions.countAll(),
                siteService.countPublic(), countActiveUsers(dayAgo),
                deploymentSiteCount());
    }

    /**
     * 最近 24 小时内的活跃<b>用户</b>数。
     *
     * <p>原来是直接拿 {@code siteService.countActiveSince(dayAgo)} 当"活跃用户" —— 那数的是
     * <b>站点</b>，所以一个账号有 2 个站点动过就会显示 2 个活跃用户。
     *
     * <p>现在取两个来源的 <b>并集</b>：有会话活动的、有站点更新的。
     * 只聊天没改站点的人和只改站点没聊天的人都要算进来。
     */
    private long countActiveUsers(Instant since) {
        Set<String> owners = new HashSet<>(sessions.findActiveOwnerIds(since));
        owners.addAll(siteService.findActiveOwnerIds(since));
        owners.removeIf(id -> id == null || id.isBlank());
        return owners.size();
    }

    /** 概览里的「部署站点」：有部署记录的未删除站点数，与 {@link #deployments(PageQuery)} 的 total 同口径 */
    private long deploymentSiteCount() {
        return deploy.countSites(aliveSites().stream().map(Site::getId).toList());
    }

    // ------------------------------------------------------------ 用户管理

    /**
     * 封禁 / 解封。封禁会同时递增会话版本，使该用户现有登录立刻失效。
     */
    @Transactional
    public AdminDtos.ActionResultView setSuspended(
            User actor, String userId, boolean suspended, String reason
    ) {
        User target = users.setSuspended(userId, suspended);
        record(actor, suspended ? AdminAuditLog.ACTION_SUSPEND_USER : "UNSUSPEND_USER",
                TARGET_USER, target.getId(), target.getEmail(), reason);
        log.info("[admin] {} {} 用户 {}，原因：{}",
                actor.getNickname(), suspended ? "封禁" : "解封", target.getEmail(), reason);
        return new AdminDtos.ActionResultView(true,
                suspended ? "已封禁该用户，其登录状态已失效" : "已解封该用户");
    }

    /**
     * 强制下线：只吊销会话，不改变封禁状态。
     */
    @Transactional
    public AdminDtos.ActionResultView forceLogout(User actor, String userId, String reason) {
        User target = users.bumpSessionVersion(userId);
        record(actor, AdminAuditLog.ACTION_FORCE_LOGOUT,
                TARGET_USER, target.getId(), target.getEmail(), reason);
        log.info("[admin] {} 强制下线用户 {}，原因：{}", actor.getNickname(), target.getEmail(), reason);
        return new AdminDtos.ActionResultView(true, "已强制下线，该用户的下一个请求将失效");
    }

    // ------------------------------------------------------------ 站点管理

    /**
     * 强制下线站点：撤除公开产物并置 BLOCKED，优先级高于作者自己的公开设置。
     *
     * <p>原因会同时落到 {@code sites.offline_reason}（作者能看到）与审计表（事后可查）。
     */
    @Transactional
    public AdminDtos.ActionResultView offlineSite(User actor, String siteId, String reason) {
        Site site = siteService.requireById(siteId);
        siteService.forceOffline(siteId, reason);
        record(actor, AdminAuditLog.ACTION_OFFLINE_SITE,
                TARGET_SITE, site.getId(), site.getName(), reason);
        log.info("[admin] {} 强制下线站点 {}，原因：{}", actor.getNickname(), site.getName(), reason);
        return new AdminDtos.ActionResultView(true, "站点已下线，公开地址立即失效");
    }

    // ------------------------------------------------------------ 重新上线审批

    /** 待审核的重新上线申请（分页，先申请的先处理） */
    public PageResult<AdminDtos.PendingRepublishView> pendingRepublish(PageQuery query) {
        return siteService.findPendingRepublish(query)
                .map(site -> AdminDtos.PendingRepublishView.of(site, nicknameOf(site.getOwnerId())));
    }

    /**
     * 同意重新上线：重新发布一次，成功后清空下线 / 申请字段。
     *
     * <p>发布失败（产物缺失、校验不过）时异常原样抛出、站点仍是 BLOCKED ——
     * 事务里没有落任何状态，作者能看到失败原因、修好产物后再申请。
     */
    @Transactional
    public SiteDtos.SiteView approveRepublish(User actor, String siteId) {
        Site site = siteService.requireById(siteId);
        Site published = siteService.approveRepublish(siteId);
        record(actor, AdminAuditLog.ACTION_APPROVE_REPUBLISH,
                TARGET_SITE, site.getId(), site.getName(), SITE_APPROVED_REASON);
        log.info("[admin] {} 同意了站点 {} 的重新上线申请", actor.getNickname(), site.getName());
        return siteService.view(published);
    }

    /**
     * 驳回重新上线申请：站点仍是 BLOCKED，{@code offline_reason} 用新的驳回理由覆盖。
     */
    @Transactional
    public SiteDtos.SiteView rejectRepublish(User actor, String siteId, String reason) {
        Site site = siteService.requireById(siteId);
        Site rejected = siteService.rejectRepublish(siteId, reason);
        record(actor, AdminAuditLog.ACTION_REJECT_REPUBLISH,
                TARGET_SITE, site.getId(), site.getName(), reason);
        log.info("[admin] {} 驳回了站点 {} 的重新上线申请，理由：{}",
                actor.getNickname(), site.getName(), reason);
        return siteService.view(rejected);
    }

    // ------------------------------------------------------------ 查询

    /**
     * 用户管理列表：<b>分页</b>，按创建时间升序（先注册的在前）。
     *
     * <p>从 {@code /api/admin/overview} 的 {@code userList} 里挪出来的独立接口：
     * 用户数会一直涨，塞在概览里意味着每次打开仪表盘都要把整张用户表拉一遍。
     *
     * <p>{@code siteCount / sessionCount} 与列表口径一致（软删除的站点不计数），
     * 逐行补上：当前页最多 {@code size} 行，代价可控；换成一个聚合查询反而要
     * 在管理模块里复制配额口径。
     *
     * <p>直接用 {@link UserMapper} 而不是给 {@code UserService} 加一个分页方法：
     * 与 {@link #aliveSites()} 同一个理由 —— 这是"管理端要什么"的读法，
     * 不该长进用户模块的对外接口里。
     */
    public PageResult<AdminDtos.AdminUserView> users(PageQuery query) {
        Page<User> page = userMapper.selectPage(query.mybatisPage(),
                new LambdaQueryWrapper<User>()
                        .orderByAsc(User::getCreatedAt)
                        .orderByAsc(User::getId));
        return query.result(page, user -> AdminDtos.AdminUserView.of(user,
                siteService.countByOwner(user.getId()),
                sessions.countByOwner(user.getId())));
    }

    /** 审计记录：<b>分页</b>，最新的在前 */
    public PageResult<AdminDtos.AuditView> auditLogs(PageQuery query) {
        Page<AdminAuditLog> page = audit.selectPage(query.mybatisPage(),
                new LambdaQueryWrapper<AdminAuditLog>()
                        .orderByDesc(AdminAuditLog::getCreatedAt)
                        .orderByDesc(AdminAuditLog::getId));
        return query.result(page, AdminDtos.AuditView::of);
    }

    /**
     * 管理端「部署记录」：<b>一个站点一行</b>，按最近上线时间倒序，<b>分页</b>。
     *
     * <h3>为什么不是一个版本一行</h3>
     * 版本内容与回滚是 Git 的事（站点详情里的时间线 + {@code POST /api/sites/{id}/rollback}），
     * 把每一次 {@code Deployment} 都摊开只会得到同一个站点重复出现好几行、
     * 中间还夹着 version=0 的 REMOVED 撤除标记 —— 那不是"上线记录"。
     * 这里只回答"哪一次上线成功了、哪一次失败了"。
     *
     * <h3>聚合规则</h3>
     * <ol>
     *   <li>只保留<b>站点仍然存在</b>（{@code sites.deleted_at IS NULL}）的行：
     *       站点都没了，展示它没有任何可执行的动作，只会给出一个点了就报
     *       「找不到站点」的「下线」按钮；</li>
     *   <li>最新版本 / 状态 / 文件数 / 体积 / 时间，取该站点最新一条<b>非 REMOVED</b> 记录
     *       （去掉撤除标记，那只是一次"撤下"）；</li>
     *   <li>{@code deployCount} = 非 REMOVED 记录数；</li>
     *   <li>只剩 REMOVED 行的站点仍然出现一行（最新字段为空、次数为 0）；
     *       站点从没上线过就没上线过，不编一个 v0 出来；</li>
     *   <li>分页作用在<b>站点维度</b>：一页 {@code size} 行 = 一页 {@code size} 个站点，
     *       {@code total} 是站点数，不是记录数（见 {@link DeployService#pageSiteIdsByLastDeploy}）。</li>
     * </ol>
     *
     * <h3>两步走：先分页查站点，再对这批站点取聚合</h3>
     * <ol>
     *   <li>{@link DeployService#pageSiteIdsByLastDeploy} 在 SQL 里 {@code GROUP BY site_id}
     *       分页，拿到"这一页的站点 id"（顺序已经是最近上线在前）与站点总数；</li>
     *   <li>只对这一页的 id 调 {@link DeployService#summarize} 取版本 / 状态 / 次数，
     *       再补上站点与主人的信息 —— 聚合成本与页大小同阶，不随总站点数增长。</li>
     * </ol>
     * 顺序不会被 {@code summarize} 改掉：它内部的排序口径（最近一次真实上线时间倒序、
     * 没有真实记录（只剩 REMOVED）的排最后）与分页 SQL 用的是同一个表达式。
     */
    public PageResult<AdminDtos.DeploymentView> deployments(PageQuery query) {
        List<Site> alive = aliveSites();
        PageResult<String> siteIds = deploy.pageSiteIdsByLastDeploy(
                alive.stream().map(Site::getId).toList(), query);
        if (siteIds.items().isEmpty()) {
            return query.result(List.of(), siteIds.total());
        }
        Map<String, Site> byId = alive.stream()
                .collect(Collectors.toMap(Site::getId, site -> site, (a, b) -> a));
        Map<String, SiteDeploymentSummary> summaries = deploy.summarize(siteIds.items()).stream()
                .collect(Collectors.toMap(SiteDeploymentSummary::siteId, summary -> summary,
                        (a, b) -> a));

        List<AdminDtos.DeploymentView> views = siteIds.items().stream()
                .map(id -> {
                    Site site = byId.get(id);
                    SiteDeploymentSummary summary = summaries.get(id);
                    if (site == null || summary == null) {
                        return null;
                    }
                    return AdminDtos.DeploymentView.of(
                            site, nicknameOf(site.getOwnerId()), summary);
                })
                .filter(Objects::nonNull)
                .toList();
        return query.result(views, siteIds.total());
    }

    /**
     * 未删除的全部站点。
     *
     * <p>直接用 {@link SiteMapper} 而不是在 {@code SiteService} 上加一个"列全部站点"的方法：
     * 那是给管理端视图用的读法，站点模块的对外接口（按主人 / 按 slug / 公开列表）里
     * 没有它的位置，硬塞进去会把"管理端要什么"漏进站点模型。
     */
    private List<Site> aliveSites() {
        return siteMapper.selectList(new LambdaQueryWrapper<Site>()
                .isNull(Site::getDeletedAt));
    }

    private String nicknameOf(String ownerId) {
        return users.byId(ownerId).map(User::getNickname).orElse("");
    }

    // ------------------------------------------------------------ 审计

    private void record(
            User actor, String action, String targetType, String targetId,
            String targetLabel, String reason
    ) {
        AdminAuditLog entry = new AdminAuditLog();
        entry.setId(IdGen.of("audit"));
        entry.setActorId(actor.getId());
        entry.setActorName(actor.getNickname());
        entry.setAction(action);
        entry.setTargetType(targetType);
        entry.setTargetId(targetId);
        entry.setTargetLabel(targetLabel);
        entry.setReason(reason);
        audit.insert(entry);
    }
}
