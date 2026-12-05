package com.loom.admin.dto;

import com.loom.admin.model.AdminAuditLog;
import com.loom.common.settings.AppSetting;
import com.loom.common.settings.Setting;
import com.loom.deploy.model.SiteDeploymentSummary;
import com.loom.site.model.Site;
import com.loom.user.model.User;
import com.loom.user.service.UserService;
import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

/** 管理模块的请求 / 响应载体。 */
public final class AdminDtos {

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

    // ------------------------------------------------------------ 响应

    /**
     * 管理端看到的用户。
     *
     * @param nickname 昵称 / 显示名（{@code users.nickname}）
     * @param username 账号标识（{@code users.username}）；可空，不是唯一键，仅供展示
     */
    public record AdminUserView(
            String id,
            String email,
            String nickname,
            String username,
            String role,
            boolean suspended,
            long siteCount,
            long sessionCount,
            String createdAt
    ) {
        public static AdminUserView of(User user, long siteCount, long sessionCount) {
            return new AdminUserView(user.getId(), user.getEmail(), user.getNickname(),
                    user.getUsername(), user.getRole().name(), user.isSuspended(), siteCount,
                    sessionCount, user.getCreatedAt() == null ? null : user.getCreatedAt().toString());
        }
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
            String lastDeployedAt
    ) {
        public static DeploymentView of(
                Site site, String ownerNickname, SiteDeploymentSummary summary
        ) {
            return new DeploymentView(
                    site.getId(), site.getSlug(), site.getName(), ownerNickname,
                    site.getStatus() == null ? null : site.getStatus().name(),
                    summary.latestVersion(),
                    summary.latestStatus() == null ? null : summary.latestStatus().name(),
                    summary.files(), summary.bytes(), summary.deployCount(),
                    summary.lastDeployedAt() == null ? null : summary.lastDeployedAt().toString());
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
