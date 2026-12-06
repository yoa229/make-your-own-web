package com.loom.admin.controller;

import com.loom.admin.dto.AdminDtos;
import com.loom.admin.service.AdminService;
import com.loom.common.api.ApiResponse;
import com.loom.common.api.PageQuery;
import com.loom.common.api.PageResult;
import com.loom.site.dto.SiteDtos;
import com.loom.user.model.User;
import com.loom.user.service.AuthService;
import jakarta.validation.Valid;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * 管理后台接口。整组路径在安全装配里要求 {@code ROLE_ADMIN}。
 *
 * <p>所有写操作都会落审计记录 —— 管理动作影响他人，必须能事后追查。
 *
 * <h3>列表一律分页</h3>
 * 后台的每一张表（用户 / 审计 / 部署 / 重新上线申请）都可能无限增长，
 * 所以全部是 {@code ?page=&size=} 的分页接口，响应用统一的
 * {@link PageResult}（{@code items/total/page/size/pages}）。
 * {@code page} 从 <b>0</b> 开始；{@code size} 默认 20、上限 100，越界自动夹紧
 * （归一化只在 {@link PageQuery#of} 里做一次）。
 *
 * <p>只有 {@code /api/admin/catalog}（引擎 / 模型目录）保持原样：那是管理员
 * 手工维护的配置，规模是个位数，分页没有意义。
 */
@RestController
@RequestMapping("/api/admin")
public class AdminController {

    private final AuthService authService;
    private final AdminService admin;

    public AdminController(AuthService authService, AdminService admin) {
        this.authService = authService;
        this.admin = admin;
    }

    @GetMapping("/overview")
    public ApiResponse<AdminDtos.OverviewView> overview() {
        requireAdmin();
        return ApiResponse.ok(admin.overview());
    }

    /**
     * 用户管理列表（分页）。
     *
     * <p>原本这份列表塞在 {@code /api/admin/overview} 的 {@code userList} 字段里 ——
     * 打开仪表盘就要拉全量用户。现在概览只留数字，列表走这里。
     */
    @GetMapping("/users")
    public ApiResponse<PageResult<AdminDtos.AdminUserView>> users(
            @RequestParam(required = false) Integer page,
            @RequestParam(required = false) Integer size
    ) {
        requireAdmin();
        return ApiResponse.ok(admin.users(PageQuery.of(page, size)));
    }

    /**
     * 新建用户 —— 自助注册关闭（设置项 {@code registration.enabled=false}）时的
     * <b>唯一</b>开户入口。
     *
     * <p>body {@code { email, nickname, password, siteLimit?, admin? }}：
     * <ul>
     *   <li>{@code siteLimit} 不传 → 用设置项 {@code default-site-limit}；</li>
     *   <li>{@code admin} 不传 → 普通用户；</li>
     *   <li>密码规则与自助注册完全一致（10-100 位），落库前经 BCrypt 哈希，
     *       响应里<b>没有</b>密码字段（{@link AdminDtos.AdminUserView} 压根没有这一项）。</li>
     * </ul>
     *
     * <p>返回 200 + 新建用户的 {@link AdminDtos.AdminUserView}：前端建完立刻把它
     * 插进列表最合理，但当前页是分页的，所以前端选择重拉当前页（口径与列表一致）。
     *
     * @throws com.loom.common.api.BizException 邮箱已存在（409）/ 参数不合法（400）
     */
    @PostMapping("/users")
    public ApiResponse<AdminDtos.AdminUserView> createUser(
            @Valid @RequestBody AdminDtos.CreateUserRequest body
    ) {
        return ApiResponse.ok(admin.createUser(requireAdmin(), body));
    }

    @PostMapping("/users/{id}/suspend")
    public ApiResponse<AdminDtos.ActionResultView> suspend(
            @PathVariable String id,
            @Valid @RequestBody AdminDtos.SuspendRequest body
    ) {
        return ApiResponse.ok(admin.setSuspended(
                requireAdmin(), id, body.suspended(), body.reason()));
    }

    /**
     * 改某个用户的账号参数：{@code {siteLimit?, nickname?, quotaLimit?}} → {@code AdminUserView}。
     *
     * <p>三个字段都是<b>不传就不改</b>；都传就一次改完。规则（服务层强制）：
     * <ul>
     *   <li>{@code siteLimit} 必须是 <b>0-1000</b> 的整数，且
     *       <b>不能小于该用户当前的站点数</b>（否则界面上会出现"已用 5 / 上限 2"）；
     *   </li>
     *   <li>{@code nickname} 不能是空白串（最长 40 字，与建用户同一套）；</li>
     *   <li>{@code quotaLimit} 是这个用户的 <b>token 额度</b>（每个平台模型一份）：
     *       <b>不传</b> = 不改；<b>显式传 {@code null}</b> = 恢复用全局默认；
     *       传数字 = 设成它（0-100,000,000，且不能小于他已经在平台模型上用掉的 token）；</li>
     *   <li>三个都不传 → <b>400</b>：一次什么都没改的"更新"没有必要，也不该落一条空审计。</li>
     * </ul>
     *
     * <p>每次成功都落一条 {@code UPDATE_USER} 审计，{@code reason} 是
     * 「站点上限 2 → 5」「额度 全局默认(500000) → 2,000,000」这种改前改后形式。
     * <b>可以改自己的上限</b>（不会踢自己下线），但要留痕。
     *
     * <p>只想"再加 50 万"请用 {@link #grantQuota}：那个接口在当前有效额度上做加法，
     * 不用先查他现在是多少。
     *
     * @return 200 + 改完之后的 {@code AdminUserView}（含最新的已用站点数 / 会话数 / 有效额度）
     * @throws com.loom.common.api.BizException 用户不存在（404）/ 参数不合法（400）
     */
    @PatchMapping("/users/{id}")
    public ApiResponse<AdminDtos.AdminUserView> updateUser(
            @PathVariable String id,
            @Valid @RequestBody AdminDtos.UpdateUserRequest body
    ) {
        return ApiResponse.ok(admin.updateUser(requireAdmin(), id, body));
    }

    /**
     * 给某个用户<b>加</b> token 额度：{@code {tokens, reason?}} → {@code AdminUserView}。
     *
     * <p>语义是"在当前有效额度上再加 N"，不是"设成 N"：
     * 他现在有专属额度就从专属值加，还跟着全局默认就从默认值加
     * （见 {@code AdminService#grantQuota}）。管理员最常说的是"再加 50 万"，
     * 这条路径不需要先读一次当前值，也不会因为两个管理员同时加而互相覆盖。
     *
     * <p>落一条 {@code GRANT_QUOTA} 审计，{@code reason} 形如
     * {@code +500,000（原 500,000 → 1,000,000）}；管理员填的说明（可选）接在「：」后面。
     *
     * <p><b>非管理员 403</b>：{@code /api/admin/**} 在安全装配里已经限死 {@code ROLE_ADMIN}，
     * {@code requireAdmin()} 是第二道保险。
     *
     * @throws com.loom.common.api.BizException 用户不存在（404）/ tokens 非正数（400）/
     *                                           加完超过个人上限（400）
     */
    @PostMapping("/users/{id}/quota/grant")
    public ApiResponse<AdminDtos.AdminUserView> grantQuota(
            @PathVariable String id,
            @Valid @RequestBody AdminDtos.GrantQuotaRequest body
    ) {
        return ApiResponse.ok(admin.grantQuota(
                requireAdmin(), id, body.tokens(), body.reason()));
    }

    /**
     * 某个用户名下的<b>全部站点</b>（含软删除的），按创建时间倒序。
     *
     * <p>不分页：一个人能有几个站点是由他账号的上限决定的（上限最大 1000，
     * 现实中是个位数），这里要是分页，用户详情里的"站点"一栏就得配一个翻页条。
     * 软删除的行带 {@code deleted=true}，前端只展示不给动作。
     */
    @GetMapping("/users/{id}/sites")
    public ApiResponse<List<AdminDtos.AdminUserSiteView>> userSites(@PathVariable String id) {
        requireAdmin();
        return ApiResponse.ok(admin.userSites(id));
    }

    /**
     * 某个用户的会话列表，按最近更新倒序、<b>最多 200 条</b>（不分页）。
     *
     * <p>200 是服务层的硬上限：一个用户通常几十个会话，分页对管理员没有意义；
     * 但没有上限的话，一个刷了几千个会话的号会把整张表拉进内存再发给浏览器。
     */
    @GetMapping("/users/{id}/sessions")
    public ApiResponse<List<AdminDtos.AdminSessionView>> userSessions(@PathVariable String id) {
        requireAdmin();
        return ApiResponse.ok(admin.userSessions(id));
    }

    /**
     * 一个会话的全部消息，按 {@code seq} 升序。
     *
     * <p><b>不检查会话属于谁</b>：这是管理员的越权读（"有权处置账号，就有权看清他在聊什么"），
     * 而路径本身在安全装配里要求 {@code ROLE_ADMIN}（{@code /api/admin/**}）。
     * 普通用户调它拿到的是 403，不是别人的聊天记录。
     *
     * <p>{@code events} 是工具事件数组，前端折叠成一行"工具调用 · N 步"；
     * 响应里<b>没有</b>每条消息的 token —— 那个数根本没落库（累计值在会话上）。
     */
    @GetMapping("/sessions/{id}/messages")
    public ApiResponse<List<AdminDtos.AdminMessageView>> sessionMessages(@PathVariable String id) {
        requireAdmin();
        return ApiResponse.ok(admin.sessionMessages(id));
    }

    @PostMapping("/users/{id}/force-logout")
    public ApiResponse<AdminDtos.ActionResultView> forceLogout(
            @PathVariable String id,
            @Valid @RequestBody(required = false) AdminDtos.ReasonRequest body
    ) {
        return ApiResponse.ok(admin.forceLogout(
                requireAdmin(), id, body == null ? null : body.reason()));
    }

    /**
     * 重置某个用户的密码：{@code {"newPassword": "..."}} → {@code {ok, message}}。
     *
     * <p>三件事一起发生：
     * <ol>
     *   <li>密码换成新的（BCrypt，明文<b>不回显、不进审计、不进日志</b>）；</li>
     *   <li>该用户 {@code sessionVersion} +1 —— <b>所有会话立刻失效</b>，
     *       他必须用新密码重新登录（密码换了而旧会话还活着，等于没换）；</li>
     *   <li>落一条 {@code RESET_PASSWORD} 审计，原因固定为「管理员重置了密码」。</li>
     * </ol>
     *
     * <p><b>不能重置自己</b>（400）：那会把自己也踢下线，而且少了"知道旧密码"这道证明；
     * 改自己的密码请走 {@code POST /api/auth/password}（要求当前密码、保住当前会话）。
     *
     * @throws com.loom.common.api.BizException 目标不存在（404）/ 目标是自己（400）/
     *                                           新密码长度不合规（400，Bean Validation）
     */
    @PostMapping("/users/{id}/password")
    public ApiResponse<AdminDtos.ActionResultView> resetPassword(
            @PathVariable String id,
            @Valid @RequestBody AdminDtos.ResetPasswordRequest body
    ) {
        return ApiResponse.ok(admin.resetPassword(requireAdmin(), id, body.newPassword()));
    }

    @PostMapping("/sites/{id}/offline")
    public ApiResponse<AdminDtos.ActionResultView> offlineSite(
            @PathVariable String id,
            @Valid @RequestBody(required = false) AdminDtos.ReasonRequest body
    ) {
        return ApiResponse.ok(admin.offlineSite(
                requireAdmin(), id, body == null ? null : body.reason()));
    }

    // ------------------------------------------------------------ 重新上线审批

    /**
     * 待审核的重新上线申请（先申请的先处理），分页。
     *
     * <p>作者先把站点下线原因看清楚，再点"申请重新上线"；这里就是管理员那一侧的队列。
     */
    @GetMapping("/sites/pending-republish")
    public ApiResponse<PageResult<AdminDtos.PendingRepublishView>> pendingRepublish(
            @RequestParam(required = false) Integer page,
            @RequestParam(required = false) Integer size
    ) {
        requireAdmin();
        return ApiResponse.ok(admin.pendingRepublish(PageQuery.of(page, size)));
    }

    /** 同意：重新发布并把站点恢复成 PUBLISHED（清空下线原因与申请） */
    @PostMapping("/sites/{id}/approve-republish")
    public ApiResponse<SiteDtos.SiteView> approveRepublish(@PathVariable String id) {
        return ApiResponse.ok(admin.approveRepublish(requireAdmin(), id));
    }

    /** 驳回：站点保持 BLOCKED，驳回理由覆盖站点的下线原因 */
    @PostMapping("/sites/{id}/reject-republish")
    public ApiResponse<SiteDtos.SiteView> rejectRepublish(
            @PathVariable String id,
            @Valid @RequestBody AdminDtos.RejectRepublishRequest body
    ) {
        return ApiResponse.ok(admin.rejectRepublish(requireAdmin(), id, body.reason()));
    }

    // ------------------------------------------------------------ 查询

    /**
     * 审计记录（分页，最新的在前）。
     *
     * <p>原来是 {@code ?limit=}：只能看"最近 N 条"，翻不了页、也不知道一共多少条。
     * 现在 {@code total} 就是全部记录数。
     */
    @GetMapping("/audit")
    public ApiResponse<PageResult<AdminDtos.AuditView>> audit(
            @RequestParam(required = false) Integer page,
            @RequestParam(required = false) Integer size
    ) {
        requireAdmin();
        return ApiResponse.ok(admin.auditLogs(PageQuery.of(page, size)));
    }

    /**
     * 部署记录：<b>一个站点一行</b>（不是一次上线一行），按最近上线时间倒序，分页。
     *
     * <p>{@code total} 与 {@code items} 都是<b>站点维度</b>：一个站点有 10 条上线记录，
     * 也只占一行、只算 1 个。站点已软删除的记录不会出现 ——
     * 站点都没了，管理端对它没有任何可执行的动作。
     */
    @GetMapping("/deployments")
    public ApiResponse<PageResult<AdminDtos.DeploymentView>> deployments(
            @RequestParam(required = false) Integer page,
            @RequestParam(required = false) Integer size
    ) {
        requireAdmin();
        return ApiResponse.ok(admin.deployments(PageQuery.of(page, size)));
    }

    /** 取当前管理员；非管理员由安全装配先拦一次，这里是第二道保险 */
    private User requireAdmin() {
        User user = authService.requireCurrent();
        if (!user.isAdmin()) {
            throw new com.loom.common.api.BizException(
                    com.loom.common.api.ErrorCode.FORBIDDEN, "需要管理员权限");
        }
        return user;
    }
}
