package com.loom.admin.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.loom.admin.dto.AdminDtos;
import com.loom.admin.model.AdminAuditLog;
import com.loom.admin.repository.AuditLogMapper;
import com.loom.agent.model.ChatSession;
import com.loom.agent.service.ModelUsageService;
import com.loom.agent.service.SessionService;
import com.loom.common.api.PageQuery;
import com.loom.common.api.PageResult;
import com.loom.common.settings.AppSetting;
import com.loom.common.settings.SettingsService;
import com.loom.common.util.IdGen;
import com.loom.deploy.model.SiteDeploymentSummary;
import com.loom.deploy.service.DeployService;
import com.loom.site.dto.SiteDtos;
import com.loom.site.model.Site;
import com.loom.site.model.SiteStatus;
import com.loom.site.repository.SiteMapper;
import com.loom.site.service.SiteService;
import com.loom.user.model.Role;
import com.loom.user.model.User;
import com.loom.user.repository.UserMapper;
import com.loom.user.service.UserService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.ArrayList;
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
 * 所有写操作都加了 {@link Transactional}（建用户、封禁、强制下线、站点下线、同意/驳回重新上线申请）：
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

    /** 站点上限的硬边界（与 {@code AdminDtos.UpdateUserRequest} 的校验同一套） */
    private static final int MIN_SITE_LIMIT = 0;
    private static final int MAX_SITE_LIMIT = 1000;

    /**
     * 管理端「某个用户的会话」最多给多少条。
     *
     * <p>那里刻意不分页（一个用户通常几十个会话），但<b>必须有上限</b>：
     * 一个刷了几千个会话的号不应该把整张表拉进内存再发给浏览器。
     */
    private static final int MAX_ADMIN_SESSIONS = 200;

    /**
     * 重置密码时写进审计的原因 —— <b>固定文案，不是管理员填的</b>。
     *
     * <p>这样审计里不可能出现密码明文：接口请求体里根本没有 reason 字段，
     * 管理员的输入里唯一的东西就是新密码，而它只流向 {@code PasswordEncoder}。
     */
    private static final String RESET_PASSWORD_REASON = "管理员重置了密码";

    private final UserService users;
    private final UserMapper userMapper;
    private final SiteService siteService;
    private final SiteMapper siteMapper;
    private final SessionService sessions;
    private final DeployService deploy;
    private final AuditLogMapper audit;
    /** 建用户时的默认站点上限（{@code default-site-limit}）从这里读，不在代码里写死 */
    private final SettingsService settings;
    /**
     * token 额度：只用来读「这个用户已经用掉多少」。
     *
     * <p>额度的<b>取值链</b>（专属额度优先、否则全局默认）也在这个服务里
     * （{@link ModelUsageService#quotaOf}），管理端不复制一份 —— 否则
     * "界面上写的额度"和"真正拦人的额度"迟早会分叉。
     */
    private final ModelUsageService usage;

    public AdminService(
            UserService users,
            UserMapper userMapper,
            SiteService siteService,
            SiteMapper siteMapper,
            SessionService sessions,
            DeployService deploy,
            AuditLogMapper audit,
            SettingsService settings,
            ModelUsageService usage
    ) {
        this.users = users;
        this.userMapper = userMapper;
        this.siteService = siteService;
        this.siteMapper = siteMapper;
        this.sessions = sessions;
        this.deploy = deploy;
        this.audit = audit;
        this.settings = settings;
        this.usage = usage;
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

    /**
     * 重置<b>别人</b>的密码 —— 用户忘了密码、平台又没有自助找回时的唯一出路。
     *
     * <h3>两件事绑在一起做</h3>
     * <ol>
     *   <li>{@link UserService#setPassword}：重哈希 + 递增 {@code sessionVersion}。
     *       递增本身就是"把人踢下线"：该用户所有会话的下一个请求都会被
     *       {@code SessionVersionFilter} 判 401，得用新密码重新登录。
     *       这是<b>必须</b>的 —— 密码换了但旧会话还活着，等于没换；</li>
     *   <li>{@code record(...)}：留一条 {@link AdminAuditLog#ACTION_RESET_PASSWORD}。
     *       原因写死成 {@link #RESET_PASSWORD_REASON}，<b>审计里绝不出现密码</b>
     *       （请求体里也没有 reason 字段可供滥用）。</li>
     * </ol>
     *
     * <h3>为什么不允许重置自己</h3>
     * 允许的话，管理员点一下就把自己<b>所有</b>会话踢下线（包括正在用的这个管理台），
     * 然后还得拿新密码重新登录 —— 而且少了"知道旧密码"这道证明。
     * 改自己的密码有更合适的入口：{@code POST /api/auth/password}，
     * 它要求当前密码、并且<b>保住当前会话</b>。这里直接拒绝并指路。
     *
     * <p>语义上也不该允许：这条路径的定位是"管理员处置他人账号"，不是个人设置。
     *
     * @param newPassword 新密码明文；只在这一层出现一瞬，落库前经 BCrypt，
     *                    <b>不回显、不进审计、不进日志</b>
     * @throws com.loom.common.api.BizException 目标不存在（404）/ 目标是自己（400）
     */
    @Transactional
    public AdminDtos.ActionResultView resetPassword(User actor, String userId, String newPassword) {
        User target = users.requireById(userId);
        if (Objects.equals(target.getId(), actor.getId())) {
            throw new com.loom.common.api.BizException(
                    com.loom.common.api.ErrorCode.PARAM_INVALID,
                    "这是你自己的账号：请到设置页用「修改密码」，那里会保住当前会话");
        }
        users.setPassword(target.getId(), newPassword);
        record(actor, AdminAuditLog.ACTION_RESET_PASSWORD, TARGET_USER,
                target.getId(), target.getEmail(), RESET_PASSWORD_REASON);
        log.info("[admin] {} 重置了 {} 的密码", actor.getNickname(), target.getEmail());
        return new AdminDtos.ActionResultView(true, "密码已重置，该用户的登录状态已失效");
    }

    /**
     * 管理员手工建用户 —— 自助注册关闭（{@code registration.enabled=false}）时的唯一开户入口。
     *
     * <h3>三件必须对齐自助注册的事</h3>
     * <ol>
     *   <li><b>密码</b>：走 {@link UserService#create} 同一个 {@code PasswordEncoder}（生产是
     *       BCrypt 12），明文只在这一层出现一瞬，<b>不落库、不回显、不进审计</b>；
     *   </li>
     *   <li><b>站点上限</b>：不传就用设置项 {@code default-site-limit}，与自助注册读的是
     *       同一项 —— 否则管理员建出来的账号会和用户自己注册的不一样；</li>
     *   <li><b>邮箱唯一</b>：由 {@link UserService#create} 在同一个事务里查重，
     *       撞了抛 {@link com.loom.common.api.ErrorCode#EMAIL_TAKEN}（409）。</li>
     * </ol>
     *
     * <p>返回的是管理端用户视图（{@link AdminDtos.AdminUserView}）：它<b>没有</b>
     * 密码字段，所以"绝不回显明文"是类型层面的事实，而不是靠人记得删。
     *
     * @param request 邮箱 / 昵称 / 密码 / 站点上限（可空）/ 是否管理员（可空）
     */
    @Transactional
    public AdminDtos.AdminUserView createUser(User actor, AdminDtos.CreateUserRequest request) {
        Role role = Boolean.TRUE.equals(request.admin()) ? Role.ADMIN : Role.USER;
        int siteLimit = request.siteLimit() == null
                ? settings.intValue(AppSetting.DEFAULT_SITE_LIMIT)
                : request.siteLimit();

        User created = users.create(
                request.email(), request.password(), request.nickname(), role, siteLimit);

        // 审计只记"角色 + 站点上限"这类管理信息；密码（哪怕是哈希）不属于审计内容
        record(actor, AdminAuditLog.ACTION_CREATE_USER, TARGET_USER,
                created.getId(), created.getEmail(),
                "角色 " + role.name() + "，站点上限 " + siteLimit);
        log.info("[admin] {} 新建用户 {}（{}，站点上限 {}）",
                actor.getNickname(), created.getEmail(), role.name(), siteLimit);

        // 新用户必然没有站点与会话，也不用为两个恒为 0 的数字再查两次库
        return AdminDtos.AdminUserView.of(created, 0, 0, effectiveQuotaOf(created));
    }

    /**
     * 改某个用户的账号参数：<b>站点数上限</b>、<b>昵称</b>、<b>token 额度</b>
     * （三样都是"不传就不改"）。
     *
     * <h3>为什么上限不能低于该用户当前的站点数</h3>
     * 上限是"还能不能再建"的判据（{@code SiteService#create} 里
     * {@code used >= siteLimit} 就拒绝）。允许设成比已用数还小，等于把一个
     * 已经超额的账号留在库里：他既建不了新站，界面上又会显示"已用 5 / 上限 2"，
     * 之后的每一次建站失败都得靠人去猜。与其造一个自相矛盾的状态，不如当场拒绝，
     * 并把<b>真实数字</b>告诉管理员（"该用户已有 5 个站点，上限不能低于它"）。
     *
     * <h3>★ token 额度同理，而且它只是「额度来源」</h3>
     * {@code quotaLimit} 写的是 {@code users.quota_limit}（这个用户每个平台模型的额度上限），
     * <b>不是余额</b>：已用量一直在 {@code model_usage.tokens_used} 里累加，
     * 剩余 = 额度 - 已用，随时推得出来。所以"加额度"就是改这一个数。
     * 下限校验用的已用量是<b>该用户在平台模型上的最大用量</b>
     * （{@link ModelUsageService#maxPlatformTokensUsed}）：只要有一个模型已经用超，
     * 把额度设到它以下就是"一保存就超限"，和站点上限那个坑一模一样。
     * {@code null} = 恢复"跟随全局默认"。
     *
     * <h3>为什么连自己也能改</h3>
     * 改上限不会踢人下线、也不改变会话，没有"改自己会把自己锁在外面"的风险
     * （不像重置密码）。管理员也是用户，给自己加一个位置是正常需求 ——
     * 但要落审计：{@code UPDATE_USER} + {@code 站点上限 2 → 5}。
     *
     * <h3>审计记什么</h3>
     * {@code reason} 由服务端拼成「站点上限 2 → 5」「昵称 林知夏 → 林」
     * 「额度 全局默认(500000) → 2,000,000」这种<b>"改前 → 改后"</b>形式
     * （多项就用「，」连接）。不写管理员自由输入：
     * 这个动作没有"原因"可填，审计只需要回答"谁把什么从多少改成了多少"。
     *
     * <p>写入走 {@link UserService#setSiteLimit} / {@link UserService#updateProfile} /
     * {@link UserService#setQuotaLimit}（各自只更一列），不整行回写，避免覆盖并发下刚变的
     * {@code session_version}。
     *
     * @param request 三个字段都可空；<b>一个都没传是 400</b>（一次什么都没改的"更新"没有意义）
     * @throws com.loom.common.api.BizException 目标不存在（404）/ 上限越界或低于已用（400）/
     *                                           额度越界或低于已用（400）/ 昵称为空（400）
     */
    @Transactional
    public AdminDtos.AdminUserView updateUser(
            User actor, String userId, AdminDtos.UpdateUserRequest request
    ) {
        User target = users.requireById(userId);
        Integer nextLimit = request.siteLimit();
        String nextNickname = trimToNull(request.nickname());
        // 三态：没传 = 不改；传了 null = 恢复全局默认；传了数 = 设成它
        boolean quotaGiven = request.hasQuotaLimit();
        Long nextQuota = request.quotaLimitValue();
        if (nextLimit == null && nextNickname == null && !quotaGiven) {
            throw new com.loom.common.api.BizException(
                    com.loom.common.api.ErrorCode.PARAM_INVALID,
                    "请至少提供站点上限、昵称、token 额度之一");
        }

        List<String> changes = new java.util.ArrayList<>();
        if (nextLimit != null) {
            if (nextLimit < MIN_SITE_LIMIT || nextLimit > MAX_SITE_LIMIT) {
                throw new com.loom.common.api.BizException(
                        com.loom.common.api.ErrorCode.PARAM_INVALID,
                        "站点上限需在 " + MIN_SITE_LIMIT + "-" + MAX_SITE_LIMIT + " 之间");
            }
            long used = siteService.countByOwner(target.getId());
            if (nextLimit < used) {
                // 数字来自数据库，管理员据此就能判断该删哪个站点
                throw new com.loom.common.api.BizException(
                        com.loom.common.api.ErrorCode.PARAM_INVALID,
                        "该用户已有 " + used + " 个站点，上限不能低于它");
            }
            changes.add("站点上限 " + target.getSiteLimit() + " → " + nextLimit);
            users.setSiteLimit(target.getId(), nextLimit);
        }
        if (nextNickname != null) {
            changes.add("昵称 " + target.getNickname() + " → " + nextNickname);
            // 昵称不能为空：updateProfile 里也会再判一次（它同时更新 initial）
            users.updateProfile(target.getId(), nextNickname);
        }
        if (quotaGiven) {
            changes.add("额度 " + quotaLabel(target.getQuotaLimit())
                    + " → " + quotaLabel(nextQuota));
            applyQuotaLimit(target, nextQuota);
        }

        User after = users.requireById(target.getId());
        record(actor, AdminAuditLog.ACTION_UPDATE_USER, TARGET_USER,
                after.getId(), after.getEmail(), String.join("，", changes));
        log.info("[admin] {} 改了用户 {}：{}", actor.getNickname(), after.getEmail(),
                String.join("，", changes));
        return AdminDtos.AdminUserView.of(after,
                siteService.countByOwner(after.getId()),
                sessions.countByOwner(after.getId()),
                effectiveQuotaOf(after));
    }

    /**
     * 在某个用户<b>当前有效额度</b>的基础上再加 {@code tokens}（管理员最常用的"再加 50 万"）。
     *
     * <h3>为什么从"当前有效额度"起步，而不是从 0 或从全局默认起步</h3>
     * <ul>
     *   <li>他已有专属额度 → 从专属值加（{@code 300,000 + 500,000 = 800,000}）；</li>
     *   <li>他还没有专属额度（{@code quota_limit = NULL}）→ 从全局默认值加，
     *       否则"加 50 万"会把他从"50 万默认"直接<b>降</b>成"50 万专属"，
     *       看起来数字没变，实际把他从全局默认里摘了出来；</li>
     *   <li>全局默认被运维配成负数（= 不限）→ 从 0 起步：负数加正数得到的是一个
     *       比 0 还小的负数，写进 {@code quota_limit} 等于"给他开了个不限额度"，
     *       而那正是运维关掉额度时想避免的事。这里取 {@code max(0, 当前值)}。</li>
     * </ul>
     *
     * <p>结果写回 {@code users.quota_limit}（不是账本）：额度是上限，
     * 已用量永远从 {@code model_usage} 推，两者互不干扰。
     *
     * <p>不做"不能低于已用量"的校验：加法只会让上限变大，天然满足下限。
     *
     * @param tokens 要加多少（&gt; 0）；加完不能超过 {@link AdminDtos#MAX_QUOTA_LIMIT}
     * @param reason 可选说明，只进审计（{@code reason} 里以「：」接在数字后面）
     * @throws com.loom.common.api.BizException 用户不存在（404）/ 数值非法（400）
     */
    @Transactional
    public AdminDtos.AdminUserView grantQuota(
            User actor, String userId, Long tokens, String reason
    ) {
        User target = users.requireById(userId);
        if (tokens == null || tokens <= 0) {
            throw new com.loom.common.api.BizException(
                    com.loom.common.api.ErrorCode.PARAM_INVALID, "增加的 token 数必须大于 0");
        }
        long before = Math.max(0L, effectiveQuotaOf(target));
        long next = before + tokens;
        if (next > AdminDtos.MAX_QUOTA_LIMIT) {
            throw new com.loom.common.api.BizException(
                    com.loom.common.api.ErrorCode.PARAM_INVALID,
                    "加完会是 " + formatTokens(next) + " tokens，超过单个用户上限 "
                            + formatTokens(AdminDtos.MAX_QUOTA_LIMIT));
        }

        users.setQuotaLimit(target.getId(), next);
        String note = "+" + formatTokens(tokens) + "（原 " + formatTokens(before)
                + " → " + formatTokens(next) + "）";
        String trimmedReason = trimToNull(reason);
        if (trimmedReason != null) {
            note = note + "：" + trimmedReason;
        }
        record(actor, AdminAuditLog.ACTION_GRANT_QUOTA, TARGET_USER,
                target.getId(), target.getEmail(), note);
        log.info("[admin] {} 给用户 {} 加了 {} tokens（{} → {}）", actor.getNickname(),
                target.getEmail(), formatTokens(tokens), formatTokens(before), formatTokens(next));

        User after = users.requireById(target.getId());
        return AdminDtos.AdminUserView.of(after,
                siteService.countByOwner(after.getId()),
                sessions.countByOwner(after.getId()),
                effectiveQuotaOf(after));
    }

    /**
     * 把一次额度变更真正写进库，并守住"不能低于已用量"这条规则。
     *
     * <p>单独拎出来是因为 {@link #updateUser} 里它要读 {@code model_usage}
     * （用户模块不能反向依赖 agent 模块，见 {@link UserService#setQuotaLimit} 的说明）。
     *
     * @param nextQuota {@code null} = 恢复全局默认（清空 {@code users.quota_limit}）
     */
    private void applyQuotaLimit(User target, Long nextQuota) {
        if (nextQuota == null) {
            users.setQuotaLimit(target.getId(), null);
            return;
        }
        if (nextQuota < 0 || nextQuota > AdminDtos.MAX_QUOTA_LIMIT) {
            throw new com.loom.common.api.BizException(
                    com.loom.common.api.ErrorCode.PARAM_INVALID,
                    "token 额度需在 0-" + formatTokens(AdminDtos.MAX_QUOTA_LIMIT) + " 之间");
        }
        long used = usage.maxPlatformTokensUsed(target.getId());
        if (nextQuota < used) {
            throw new com.loom.common.api.BizException(
                    com.loom.common.api.ErrorCode.PARAM_INVALID,
                    "该用户已用 " + formatTokens(used) + " tokens，额度不能低于它");
        }
        users.setQuotaLimit(target.getId(), nextQuota);
    }

    /**
     * 全平台<b>默认</b>额度（{@code app_settings.free-token-quota}，默认 50 万，负数 = 不限）。
     *
     * <p>它只是<b>没有专属额度时</b>的兜底值。要"这个用户此刻真正生效的额度"请用
     * {@link #effectiveQuotaOf} —— 两者在开过小灶的用户身上不是同一个数，
     * 混用会写出"界面上写着 200 万，审计里却记成 50 万"这种自相矛盾的记录。
     */
    private long globalQuotaLimit() {
        return settings.longValue(AppSetting.FREE_TOKEN_QUOTA);
    }

    /**
     * 这个用户此刻的<b>有效额度</b>：专属值优先，否则全局默认。
     *
     * <p>取值链只有一份实现（{@link ModelUsageService#quotaOf(User)}），管理端不复制 ——
     * 否则"界面上写的额度"和"真正拦人的额度"迟早会分叉。这里传的是<b>手里已有的用户行</b>，
     * 所以列表页不会为每一行多发一条查询。
     */
    private long effectiveQuotaOf(User user) {
        return usage.quotaOf(user).limit();
    }

    /**
     * 审计与界面上显示用的额度写法。
     *
     * <p>{@code null} 写成 {@code 全局默认(500000)} 而不是 {@code null} 或者 {@code —}：
     * 事后看审计的人要能立刻知道"当时默认值是多少"，否则 {@code NULL} 就是一句空话。
     */
    private String quotaLabel(Long quotaLimit) {
        return quotaLimit == null
                ? "全局默认(" + globalQuotaLimit() + ")"
                : formatTokens(quotaLimit);
    }

    /** 千分位：{@code 1000000 → 1,000,000}。审计与界面都用它，避免两边格式不一致 */
    static String formatTokens(long tokens) {
        return String.format(java.util.Locale.ROOT, "%,d", tokens);
    }

    // ------------------------------------------------------------ 某个用户的详情（站点 / 会话）

    /**
     * 某个用户名下的<b>全部</b>站点，按创建时间倒序 —— <b>包含软删除的</b>。
     *
     * <p>这里刻意<b>不</b>复用 {@link SiteService#findByOwner}：那个的口径是
     * "这个用户现在还剩什么"（{@code deleted_at IS NULL}），是给用户自己看的。
     * 管理员打开一个人的档案，要回答的是"他名下到底有过什么、删过什么"，
     * 所以软删除的行照列，只是标上 {@code deleted=true} 让前端不给动作。
     *
     * <p>所以直接用 {@link SiteMapper}（与 {@link #aliveSites()} 同一个理由：
     * 这是"管理端要什么"的读法，不该长进站点模块的对外接口里）。
     *
     * @throws com.loom.common.api.BizException 用户不存在（404）
     */
    public List<AdminDtos.AdminUserSiteView> userSites(String userId) {
        User target = users.requireById(userId);
        return siteMapper.selectList(new LambdaQueryWrapper<Site>()
                        .eq(Site::getOwnerId, target.getId())
                        .orderByDesc(Site::getCreatedAt)
                        .orderByDesc(Site::getId))
                .stream()
                .map(AdminDtos.AdminUserSiteView::of)
                .toList();
    }

    /**
     * 某个用户的会话，按最近更新倒序，<b>最多 {@value #MAX_ADMIN_SESSIONS} 条</b>（不分页）。
     *
     * <p>每行带消息条数（{@link SessionService#countMessagesBySession} 一次 GROUP BY 算出来）
     * 与累计 token —— 管理员据此判断"这个号是不是真的在用"，不用点进每个会话。
     *
     * @throws com.loom.common.api.BizException 用户不存在（404）
     */
    public List<AdminDtos.AdminSessionView> userSessions(String userId) {
        User target = users.requireById(userId);
        List<ChatSession> found =
                sessions.findByOwnerNewestFirst(target.getId(), MAX_ADMIN_SESSIONS);
        Map<String, Long> messageCounts = sessions.countMessagesBySession(
                found.stream().map(ChatSession::getId).toList());
        return found.stream()
                .map(session -> AdminDtos.AdminSessionView.of(
                        session, messageCounts.getOrDefault(session.getId(), 0L)))
                .toList();
    }

    /**
     * 一个会话的<b>全部消息</b>，按 {@code seq} 升序（会话内唯一的稳定顺序）。
     *
     * <p>这是管理员的<b>越权读</b>：不检查会话属于谁。路径本身在安全装配里要求
     * {@code ROLE_ADMIN}（{@code /api/admin/**}），所以"别人的会话也能看"是<b>设计</b>，
     * 不是漏了一道鉴权 —— 管理员有权处置账号，就有权看清他在聊什么。
     * 但这意味着这些内容不许进日志、不许导出：{@link #sessionMessages} 只读不写、不落审计
     * （看不是管理动作，改了才是）。
     *
     * @throws com.loom.common.api.BizException 会话不存在（404，{@code SESSION_NOT_FOUND}）
     */
    public List<AdminDtos.AdminMessageView> sessionMessages(String sessionId) {
        sessions.requireById(sessionId);
        return sessions.history(sessionId).stream()
                .map(AdminDtos.AdminMessageView::of)
                .toList();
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
                sessions.countByOwner(user.getId()),
                // 列表里那一列「有效额度」：开过小灶的显示专属值，其余回落全局默认
                effectiveQuotaOf(user)));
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
     *   <li>顺带标出<b>发布漂移</b>：{@code PUBLISHED} 但磁盘上没有 {@code deploy/s/{slug}/index.html}
     *       的行带上 {@code drift=true} + {@code driftReason}（漂移的成因与"为什么不自动修"见
     *       {@link #auditPublishedDrift()}）。</li>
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
                    // 只有 PUBLISHED 的行才可能"漂"：其它状态本来就不该有产物
                    return AdminDtos.DeploymentView.of(
                            site, nicknameOf(site.getOwnerId()), summary, driftReasonOf(site));
                })
                .filter(Objects::nonNull)
                .toList();
        return query.result(views, siteIds.total());
    }

    /**
     * 启动时核查<b>发布漂移</b>：{@code status='PUBLISHED'} 且未删除的站点，
     * 磁盘上是否真有 {@code deploy/s/{slug}/index.html}。
     *
     * <h3>为什么要查</h3>
     * 产物在磁盘上、状态在 MySQL 里，两者可能分叉：手工清过 {@code deploy/s/}、
     * 换机器只恢复了数据库、卷挂载掉了…… 站点中心里它还是"已公开"，点进去却 404。
     * 这件事只会体现在用户投诉里，不查就永远没人知道。
     *
     * <p><b>只报告，不自动修复</b>：自动重新发布要重读站点工作区，可能把用户没准备好的
     * 新内容推上线，风险远大于收益。每条漂移都打 WARN，运维看到后自己决定重发还是下线。
     *
     * @return 漂移列表（没有漂移时为空）；调用方用它的 size 决定汇总日志的措辞
     */
    public List<PublishedDrift> auditPublishedDrift() {
        List<Site> published = siteMapper.selectList(new LambdaQueryWrapper<Site>()
                .eq(Site::getStatus, SiteStatus.PUBLISHED)
                .isNull(Site::getDeletedAt));
        List<PublishedDrift> drifted = new ArrayList<>();
        for (Site site : published) {
            String reason = driftReasonOf(site);
            if (reason == null) {
                continue;
            }
            drifted.add(new PublishedDrift(site.getId(), site.getSlug(), reason));
            log.warn("[admin] 发布漂移：站点 {}（{}）状态是 PUBLISHED，但{}；不会自动修复，请人工确认",
                    site.getId(), site.getSlug(), reason);
        }
        return List.copyOf(drifted);
    }

    /**
     * 一处发布漂移：库里说这个站点已公开，磁盘上没有产物。
     *
     * @param reason 给人看的一句话（来自 {@link DeployService#missingArtifactReason(String)}）
     */
    public record PublishedDrift(String siteId, String slug, String reason) {
    }

    /**
     * 这个站点的产物有没有漂（见 {@link #auditPublishedDrift()}）。
     *
     * <p>非 {@code PUBLISHED} 一律视为"没漂"：撤下来的站点目录被删掉是<b>正常行为</b>
     * （{@code undeploy} 就是这么做的），报出来只会是噪声。
     */
    private String driftReasonOf(Site site) {
        if (site.getStatus() != SiteStatus.PUBLISHED) {
            return null;
        }
        return deploy.missingArtifactReason(site.getSlug());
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

    /**
     * {@code "  "} → {@code null}。
     *
     * <p>PATCH 的语义是"没传 = 不改"，所以空白昵称必须被当成"没传"之前先判掉：
     * 否则 {@code {"nickname": "   "}} 会变成一次把昵称改成空串的更新
     * （{@code users.nickname} 在库里有 NOT NULL，但空串能存进去，界面上就成了一张空卡片）。
     * 这里把它折成 {@code null}，再由"两个都没传 → 400"那条规则接住。
     */
    private static String trimToNull(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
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
