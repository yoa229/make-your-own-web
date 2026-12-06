package com.loom.admin.dto;

import com.fasterxml.jackson.databind.JsonNode;
import com.loom.admin.model.AdminAuditLog;
import com.loom.agent.model.ChatMessage;
import com.loom.agent.model.ChatSession;
import com.loom.agent.model.ToolEvent;
import com.loom.common.settings.AppSetting;
import com.loom.common.settings.Setting;
import com.loom.deploy.model.SiteDeploymentSummary;
import com.loom.site.model.Site;
import com.loom.user.model.User;
import com.loom.user.service.UserService;
import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

import java.util.List;

/** 管理模块的请求 / 响应载体。 */
public final class AdminDtos {

    /**
     * 单个用户 token 额度的硬上限（1 亿）。
     *
     * <p>为什么要有上限：额度是"平台替你出多少钱"的承诺，无限大等于没有这条规则；
     * 而 {@code users.quota_limit} 是 {@code BIGINT}，不设界就能写进天文数字，
     * 界面上也显示成一串让人没法核对的 0。需要更多就分批加（grant 接口）。
     */
    public static final long MAX_QUOTA_LIMIT = 100_000_000L;

    private AdminDtos() {
    }

    // ------------------------------------------------------------ 请求

    public record SuspendRequest(
            boolean suspended,
            @Size(max = 200, message = "原因最长 200 字") String reason
    ) {
    }

    public record ReasonRequest(
            @Size(max = 200, message = "原因最长 200 字") String reason
    ) {
    }

    /**
     * 管理员手工建用户（{@code POST /api/admin/users}）。
     *
     * <p>自助注册关掉之后，这是<b>唯一</b>的开户入口，所以它的校验必须和自助注册
     * 一模一样 —— 否则同一个平台会长出两套密码长度、两种昵称长度，
     * 用户下次自己在设置页改资料时才发现规则不同。
     * 密码规则直接照抄 {@code UserDtos.RegisterRequest}：<b>10-100 位</b>。
     *
     * @param nickname 昵称 / 显示名（{@code users.nickname}），必填
     * @param siteLimit 站点数上限；<b>不传</b>就用设置项 {@code default-site-limit}
     * @param admin     是否管理员；不传（{@code null}）就是普通用户 ——
     *                  不写成 {@code boolean}，就是为了区分"没传"和"传了 false"
     */
    public record CreateUserRequest(
            @Email(message = "邮箱格式不正确") @NotBlank(message = "邮箱不能为空") String email,
            @NotBlank(message = "昵称不能为空")
            @Size(max = 40, message = "昵称最长 40 字") String nickname,
            @NotBlank(message = "密码不能为空")
            @Size(min = UserService.MIN_PASSWORD_LENGTH, max = UserService.MAX_PASSWORD_LENGTH,
                    message = "密码长度需在 10-100 之间") String password,
            @Min(value = 0, message = "站点上限不能为负数") Integer siteLimit,
            Boolean admin
    ) {
    }

    /**
     * 管理员重置某个用户的密码（{@code POST /api/admin/users/{id}/password}）。
     *
     * <p>body <b>只有新密码一项</b>：没有"原因"字段，是刻意的 ——
     * 审计的理由由服务端写死（「管理员重置了密码」），管理员没有任何地方
     * 能把密码抄进审计。想写明原因也别无入口，这是安全性与可审计性之间的取舍：
     * 一条"重置了密码"的记录已经足够回答"这个号谁动过"。
     *
     * <p>长度规则与注册 / 建用户 / 自助改密码<b>同一套</b>（直接引用
     * {@link UserService#MIN_PASSWORD_LENGTH} 与 {@link UserService#MAX_PASSWORD_LENGTH}）。
     *
     * @param newPassword 给目标用户设置的新密码；明文只在这一层出现一瞬，
     *                    落库前经 BCrypt，<b>不回显、不落审计</b>
     */
    public record ResetPasswordRequest(
            @NotBlank(message = "新密码不能为空")
            @Size(min = UserService.MIN_PASSWORD_LENGTH, max = UserService.MAX_PASSWORD_LENGTH,
                    message = "密码长度需在 10-100 之间") String newPassword
    ) {
    }

    /**
     * 驳回重新上线申请。<b>理由必填</b>：驳回会用这条理由覆盖站点的
     * {@code offline_reason}，作者下一次看到的就是它 —— 留空等于没说为什么。
     */
    public record RejectRepublishRequest(
            @NotBlank(message = "请填写驳回理由")
            @Size(max = 200, message = "驳回理由最长 200 字") String reason
    ) {
    }

    /**
     * 改某个用户的账号参数（{@code PATCH /api/admin/users/{id}}）。
     *
     * <p><b>每一字段都是"没传 = 不改"</b>：只传 {@code siteLimit} 就只动上限，
     * 只传 {@code nickname} 就只动昵称。一个都不传是 400（一次什么都没改的
     * "更新"没有意义，也不该落一条空审计）。
     *
     * <p>为什么上限要单独走这条接口，而不是让人去改 {@code users} 表：
     * 建用户时能设上限（{@link CreateUserRequest#siteLimit}），但建完之后原来<b>没有任何入口</b>
     * 能改它 —— 用户多要一个位置，管理员只能重建账号。
     *
     * <h3>★ {@code quotaLimit} 为什么是 {@link JsonNode} 而不是 {@code Long}</h3>
     * 它是<b>三态</b>的，而 {@code Long} 只能表达两态：
     * <ul>
     *   <li><b>没传这个键</b> → 不改额度（例如只改昵称时）；</li>
     *   <li>{@code "quotaLimit": null} → <b>恢复用全局默认</b>（清掉专属额度）；</li>
     *   <li>{@code "quotaLimit": 2000000} → 设成这个数。</li>
     * </ul>
     * 如果声明成 {@code Long}，"没传"和"传了 null"在 Jackson 里都变成 {@code null}，
     * 于是一次 {@code {"nickname":"阿萝"}} 会顺手把专属额度清掉 —— 一个安静的破坏性副作用。
     * {@code JsonNode} 能区分两者：键不存在时字段是 {@code null}，
     * 显式传 {@code null} 时是 {@link com.fasterxml.jackson.databind.node.NullNode}。
     * 范围校验（0-1e8）仍在服务层做，并且有测试锁住。
     *
     * @param siteLimit 站点数上限，<b>0-1000 的整数</b>；另外还要求
     *                  <b>不小于该用户当前的站点数</b>（否则他的现有站点就已经超额了），
     *                  这条读站点的规则只有服务层能判（见 {@code AdminService#updateUser}）
     * @param nickname  昵称 / 显示名，最长 40 字（与建用户、自助改资料同一套规则）
     * @param quotaLimit token 额度（每个平台模型一份）：见上面的三态说明；
     *                   另有"不能低于该用户已用量"这条读账本的规则，同样在服务层判
     */
    public record UpdateUserRequest(
            @Min(value = 0, message = "站点上限不能为负数")
            @Max(value = 1000, message = "站点上限最大 1000")
            Integer siteLimit,
            @Size(max = 40, message = "昵称最长 40 字") String nickname,
            JsonNode quotaLimit
    ) {

        /** 请求体里<b>有没有</b>这个键（显式传 {@code null} 也算有） */
        public boolean hasQuotaLimit() {
            return quotaLimit != null;
        }

        /** 显式传了 {@code null}：恢复"跟随全局默认" */
        public boolean clearsQuotaLimit() {
            return quotaLimit != null && quotaLimit.isNull();
        }

        /**
         * 传进来的额度值；没传 / 传了 {@code null} 时返回 {@code null}。
         *
         * <p>非整数（{@code 1.5} / {@code "500000"} / {@code true}）直接 400：
         * 额度是整数 token，换成别的类型说明调用方搞错了契约，不该猜。
         *
         * @throws com.loom.common.api.BizException {@code PARAM_INVALID} 不是整数
         */
        public Long quotaLimitValue() {
            if (quotaLimit == null || quotaLimit.isNull()) {
                return null;
            }
            if (!quotaLimit.isIntegralNumber() || !quotaLimit.canConvertToLong()) {
                throw new com.loom.common.api.BizException(
                        com.loom.common.api.ErrorCode.PARAM_INVALID,
                        "token 额度必须是整数");
            }
            return quotaLimit.asLong();
        }
    }

    /**
     * 管理员给某个用户<b>加</b>额度（{@code POST /api/admin/users/{id}/quota/grant}）。
     *
     * <p>为什么在 {@code PATCH} 之外还要一个 grant：管理员的日常说法是
     * "给他再加 50 万"，而不是"把他改成 150 万"。前者不需要先查他现在是多少，
     * 也天然不会因为并发（两个管理员同时加）而互相覆盖 —— 加法在服务端做。
     *
     * <p>口径：在<b>当前有效额度</b>（专属额度；没有就从全局默认起步）上加 {@code tokens}，
     * 结果写回 {@code users.quota_limit}。这<b>不等于</b>"把额度重置成 N"。
     *
     * @param tokens 要加多少（&gt; 0，最大 100,000,000）；加完不能超过上限
     * @param reason 可选的说明，只用于审计；不填就只记数字（{@code +500,000（原 … → …）}）
     */
    public record GrantQuotaRequest(
            @NotNull(message = "请填写要增加的 token 数")
            @Min(value = 1, message = "增加的 token 数必须大于 0")
            @Max(value = AdminDtos.MAX_QUOTA_LIMIT, message = "一次最多加 100,000,000 tokens")
            Long tokens,
            @Size(max = 200, message = "原因最长 200 字") String reason
    ) {
    }

    // ------------------------------------------------------------ 响应

    /**
     * 管理端看到的用户。
     *
     * @param nickname 昵称 / 显示名（{@code users.nickname}）
     * @param username 账号标识（{@code users.username}）；可空，不是唯一键，仅供展示
     * @param siteCount 已用站点数（软删除的不计，与用户端配额口径一致）
     * @param siteLimit 站点数上限（{@code users.site_limit}）；管理员可在用户详情里改，
     *                  「已用 / 上限」两个数字要一起出现才有意义
     * @param quotaLimit 该用户的 <b>token 额度覆盖值</b>（{@code users.quota_limit}）：
     *                   {@code null} = 跟随全局默认，非空 = 专属额度。
     *                   前端显示"专属 / 全局默认"要看它，而不是看
     *                   {@code effectiveQuotaLimit}（那只是个数字，看不出是不是开过小灶）
     * @param effectiveQuotaLimit 解析后的<b>实际生效额度</b>（专属值，或全局默认）。
     *                   列表页那一列直接显示它 —— 管理员要"一眼看出谁被开过小灶"，
     *                   就得先有一个能比较的数字。负数表示全平台不限（运维开关）
     */
    public record AdminUserView(
            String id,
            String email,
            String nickname,
            String username,
            String role,
            boolean suspended,
            long siteCount,
            int siteLimit,
            long sessionCount,
            String createdAt,
            Long quotaLimit,
            long effectiveQuotaLimit
    ) {
        public static AdminUserView of(
                User user, long siteCount, long sessionCount, long effectiveQuotaLimit
        ) {
            return new AdminUserView(user.getId(), user.getEmail(), user.getNickname(),
                    user.getUsername(), user.getRole().name(), user.isSuspended(), siteCount,
                    user.getSiteLimit(), sessionCount,
                    user.getCreatedAt() == null ? null : user.getCreatedAt().toString(),
                    user.getQuotaLimit(), effectiveQuotaLimit);
        }
    }

    /**
     * 某个用户的站点（{@code GET /api/admin/users/{id}/sites} 的元素）。
     *
     * <p>与管理端其它列表不同，这里<b>包含软删除的站点</b>（{@code deleted=true}）：
     * 管理员打开一个用户，要看的是"他名下到底有过什么"，而不是"还剩什么"。
     * 已删除的行前端只展示、不给动作（对它下线没有意义）。
     *
     * <p>{@code status} 是站点状态机（DRAFT / READY / PUBLISHED / BLOCKED / DELETED），
     * 前端用既有 {@code statusLabel} / {@code statusTone} 渲染胶囊 —— 不要另起一套文案。
     *
     * @param deployVersion 每次成功发布 +1；0 = 从没上线过
     * @param deleted       软删除标记；{@code status} 此时通常也是 DELETED
     */
    public record AdminUserSiteView(
            String id,
            String slug,
            String name,
            String status,
            long visits,
            int deployVersion,
            String category,
            String createdAt,
            String publishedAt,
            boolean deleted
    ) {
        public static AdminUserSiteView of(Site site) {
            return new AdminUserSiteView(
                    site.getId(), site.getSlug(), site.getName(),
                    site.getStatus() == null ? null : site.getStatus().name(),
                    site.getVisits(), site.getDeployVersion(), site.getCategory(),
                    iso(site.getCreatedAt()), iso(site.getPublishedAt()),
                    site.getDeletedAt() != null);
        }
    }

    /**
     * 某个用户的会话（{@code GET /api/admin/users/{id}/sessions} 的元素）。
     *
     * <p>按 {@code updated_at} 倒序、<b>最多 200 条</b>（不分页）：一个用户通常几十个会话，
     * 分页对管理员没有意义；上限是防止极端账号把整张表拉进内存。
     *
     * @param messageCount 该会话的消息条数（一次 GROUP BY 算出来，不是逐会话 count）
     * @param tokens       该会话累计 token（{@code sessions.tokens}，会话级而不是消息级）
     */
    public record AdminSessionView(
            String id,
            String title,
            String agentId,
            String modelId,
            String siteId,
            long messageCount,
            int tokens,
            String createdAt,
            String updatedAt
    ) {
        public static AdminSessionView of(ChatSession session, long messageCount) {
            return new AdminSessionView(
                    session.getId(), session.getTitle(), session.getAgentId(),
                    session.getModelId(), session.getSiteId(), messageCount,
                    session.getTokens(), iso(session.getCreatedAt()), iso(session.getUpdatedAt()));
        }
    }

    /**
     * 会话里的一条消息（{@code GET /api/admin/sessions/{id}/messages} 的元素），按 {@code seq} 升序。
     *
     * <p>{@code events} 是工具事件数组（只读展示，前端折叠成一行"工具调用 · N 步"）。
     *
     * <p><b>没有 {@code tokens} 字段</b>：{@code messages} 表只存 content 与 events，
     * 每条消息的 token 用量<b>根本没有落库</b>（累计值在 {@code sessions.tokens} 上）。
     * 宁可少一个字段，也不编一个 0 出来冒充真实用量。
     *
     * <p>{@code content} 是模型/用户写的原文（Markdown 或纯文本），前端自行渲染；
     * 管理端能看用户对话是<b>有权访问</b>（`/api/admin/**` 已由安全装配限死 ROLE_ADMIN），
     * 但这也意味着内容不该被写进日志或导出去。
     */
    public record AdminMessageView(
            String id,
            int seq,
            String role,
            String content,
            List<ToolEvent> events,
            String createdAt
    ) {
        public static AdminMessageView of(ChatMessage message) {
            List<ToolEvent> events = message.getEvents() == null ? List.of() : message.getEvents();
            return new AdminMessageView(
                    message.getId(), message.getSeq(), message.getRole(),
                    message.getContent(), events, iso(message.getCreatedAt()));
        }
    }

    /** {@code Instant → ISO-8601 字符串}；空值就是空值，不编一个时间出来 */
    private static String iso(java.time.Instant instant) {
        return instant == null ? null : instant.toString();
    }

    /**
     * 概览数字。
     *
     * <p><b>只有数字，没有列表</b>：用户列表已经挪到 {@code GET /api/admin/users}
     * （独立分页）。概览是仪表盘，一屏放不下全量用户，也没必要为了让"用户数"
     * 和"用户列表"出现在同一个响应里，就把整张用户表塞进来。
     */
    public record OverviewView(
            long users,
            long sites,
            long sessions,
            long publicSites,
            long activeToday,
            long deployments
    ) {
    }

    public record AuditView(
            String id,
            String actorId,
            String actorName,
            String action,
            String targetType,
            String targetId,
            String targetLabel,
            String reason,
            String createdAt
    ) {
        public static AuditView of(AdminAuditLog log) {
            return new AuditView(log.getId(), log.getActorId(), log.getActorName(), log.getAction(),
                    log.getTargetType(), log.getTargetId(), log.getTargetLabel(), log.getReason(),
                    log.getCreatedAt() == null ? null : log.getCreatedAt().toString());
        }
    }

    /**
     * 管理端「部署记录」的一行 —— <b>一个站点一行</b>，不是一次上线一行。
     *
     * <p>部署记录<b>不是版本库</b>：某一版的内容与回滚由站点的 Git 时间线负责
     * （{@code POST /api/sites/{id}/rollback}）。这里只回答两件事：
     * 这个站点最近一次上线成没成、一共上线过几次。
     *
     * <p>只出现在<b>站点仍然存在</b>的行上：站点都没了（软删除），
     * 展示它没有任何可执行的动作，只会给出一个点了就报「找不到站点」的按钮。
     *
     * @param siteStatus     站点当前状态（DRAFT / READY / PUBLISHED / BLOCKED）；
     *                       前端只对 {@code PUBLISHED} 的行显示「下线」
     * @param latestVersion  最新一条非 REMOVED 记录的版本号；只有撤除标记时为 {@code null}
     * @param latestStatus   同一条记录的状态（DEPLOYING / LIVE / FAILED）；只有撤除标记时为 {@code null}
     * @param deployCount    真正上线过几次（非 REMOVED 记录数），撤销那次不算
     * @param lastDeployedAt 最近一次上线的时间；只有撤除标记时为 {@code null}
     * @param drift          发布漂移：站点状态是 {@code PUBLISHED}，磁盘上却没有
     *                       {@code deploy/s/{slug}/index.html}。<b>只报告，不自动修复</b>
     *                       （自动重发可能把用户没准备好的内容推上线）
     * @param driftReason    漂移的具体原因（一句话，例如"磁盘上没有发布产物目录"）；
     *                       一致时（以及非 PUBLISHED 的行）为 {@code null}
     */
    public record DeploymentView(
            String siteId,
            String slug,
            String name,
            String ownerNickname,
            String siteStatus,
            Integer latestVersion,
            String latestStatus,
            int files,
            long bytes,
            long deployCount,
            String lastDeployedAt,
            boolean drift,
            String driftReason
    ) {
        public static DeploymentView of(
                Site site, String ownerNickname, SiteDeploymentSummary summary, String driftReason
        ) {
            return new DeploymentView(
                    site.getId(), site.getSlug(), site.getName(), ownerNickname,
                    site.getStatus() == null ? null : site.getStatus().name(),
                    summary.latestVersion(),
                    summary.latestStatus() == null ? null : summary.latestStatus().name(),
                    summary.files(), summary.bytes(), summary.deployCount(),
                    summary.lastDeployedAt() == null ? null : summary.lastDeployedAt().toString(),
                    driftReason != null, driftReason);
        }
    }

    public record ActionResultView(boolean ok, String message) {
    }

    // ------------------------------------------------------------ 可调设置项

    /**
     * 改一项设置：{@code {"value": "100"}}。
     *
     * <p>值一律走字符串：类型由该项自己的 {@code valueType} 决定（见
     * {@code com.loom.common.settings.SettingType}），服务端再按类型校验。
     * 不在这里用 {@code Integer}/{@code Boolean} 之类的窄类型 —— 那样每种类型都要一个
     * 请求体，而且"传了 1.5 给 INT"这种错误会更晚才被发现。
     */
    public record SettingUpdateRequest(
            @NotNull(message = "请填写设置项的值") String value
    ) {
    }

    /**
     * 管理端看到的一项设置。
     *
     * @param key          键名（{@code model.max-output-tokens}）
     * @param value        当前值（库里存的那一份）
     * @param valueType    {@code INT / LONG / BOOLEAN / STRING}
     * @param description  说明；库里为空时用代码里登记的说明兜底
     * @param updatedAt    最近一次更新时间（ISO-8601，UTC）
     * @param defaultValue 代码里的默认值 —— 让管理员知道"改坏了能回到哪"；
     *                     手工往表里加的未知键为 {@code null}
     */
    public record SettingView(
            String key,
            String value,
            String valueType,
            String description,
            String updatedAt,
            String defaultValue
    ) {
        public static SettingView of(Setting row) {
            AppSetting registered = AppSetting.find(row.getKey()).orElse(null);
            String valueType = row.getValueType();
            String description = row.getDescription();
            if (registered != null) {
                if (valueType == null || valueType.isBlank()) {
                    valueType = registered.type().name();
                }
                if (description == null || description.isBlank()) {
                    description = registered.description();
                }
            }
            return new SettingView(
                    row.getKey(), row.getValue(), valueType, description,
                    row.getUpdatedAt() == null ? null : row.getUpdatedAt().toString(),
                    registered == null ? null : registered.defaultValue());
        }
    }

    /**
     * 重新上线申请的待审核项。
     *
     * <p>管理员做判断需要的全部信息：谁的站点、之前为什么被下线、什么时候申请的、
     * 申请人自己怎么解释。按 {@code republishRequestedAt} 升序（先申请先处理）。
     */
    public record PendingRepublishView(
            String siteId,
            String name,
            String slug,
            String ownerNickname,
            String offlineReason,
            String offlineAt,
            String republishRequestedAt,
            String republishNote
    ) {
        public static PendingRepublishView of(Site site, String ownerNickname) {
            return new PendingRepublishView(
                    site.getId(), site.getName(), site.getSlug(), ownerNickname,
                    site.getOfflineReason(), iso(site.getOfflineAt()),
                    iso(site.getRepublishRequestedAt()), site.getRepublishNote());
        }

        private static String iso(java.time.Instant instant) {
            return instant == null ? null : instant.toString();
        }
    }
}
