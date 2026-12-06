package com.loom.admin.model;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import com.loom.common.repository.Identifiable;
import com.loom.common.repository.InstantTypeHandler;
import com.loom.common.util.Timestamps;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.Instant;

/**
 * 一条管理操作审计记录。落地在 {@code audit_logs} 表。
 *
 * <p>管理动作会直接影响别人的账号与站点，所以"谁、何时、对谁、做了什么、为什么"
 * 必须留痕。这张表<b>只追加</b>，任何接口都不提供修改或删除。
 *
 * <p>"最新在前"按 {@code created_at} 判定；实体时间戳用 {@link Timestamps#now()}
 * （同一进程内严格递增），这样同一毫秒写入的多条记录顺序也稳定。
 */
@Data
@NoArgsConstructor
@TableName(value = "audit_logs", autoResultMap = true)
public class AdminAuditLog implements Identifiable {

    /** 用户封禁 / 解封 */
    public static final String ACTION_SUSPEND_USER = "SUSPEND_USER";
    /**
     * 管理员手工建用户（自助注册关闭时的唯一开户入口）。
     *
     * <p>和 {@code SUSPEND_USER} 同类，都是"别人的账号被这个管理员创造/改变了"，
     * 所以必须留痕：谁建的、建的是谁、给了什么角色与多大的站点上限。
     */
    public static final String ACTION_CREATE_USER = "CREATE_USER";
    /**
     * 管理员改了某个用户的账号参数（{@code PATCH /api/admin/users/{id}}）。
     *
     * <p>目前是三项：站点数上限、昵称、token 额度。和 {@code CREATE_USER} 一样属于
     * "管理员改了别人的账号"，必须留痕 —— 尤其是上限：它决定这个人还能不能建站，
     * 事后被问"为什么他能建第 5 个站"时，答案只可能在这张表里。
     *
     * <p>{@code reason} 由服务端拼成 {@code 站点上限 2 → 5} 这种"改前 → 改后"形式，
     * 不含管理员自由输入 —— 这个动作没有"原因"可填，也不该有。
     * 额度那一项写成 {@code 额度 全局默认(500000) → 2,000,000}：
     * "全局默认(500000)" 是为了让事后看审计的人知道 {@code NULL} 当时等于多少，
     * 而不是对着一个 {@code null} 猜。
     */
    public static final String ACTION_UPDATE_USER = "UPDATE_USER";
    /**
     * 管理员给某个用户<b>加了</b> token 额度（{@code POST /api/admin/users/{id}/quota/grant}）。
     *
     * <p>和 {@code UPDATE_USER} 的区别是"增量"而不是"设成"：这个动作的语义是
     * 「在他<b>当前有效额度</b>的基础上再加 N」，所以审计里必须同时留下三个数字
     * （加了多少、原值、新值），否则事后没法回答"这 200 万是一天里加了四次，还是一次给的"。
     *
     * <p>{@code reason} 形如 {@code +500,000（原 500,000 → 1,000,000）}；
     * 管理员填的说明（可选）以「：」接在后面。不带说明时就是纯数字。
     */
    public static final String ACTION_GRANT_QUOTA = "GRANT_QUOTA";
    /** 强制下线（吊销会话） */
    public static final String ACTION_FORCE_LOGOUT = "FORCE_LOGOUT";
    /**
     * 管理员重置了某个用户的密码（{@code POST /api/admin/users/{id}/password}）。
     *
     * <p>和 {@code SUSPEND_USER} / {@code FORCE_LOGOUT} 是同一类事情：管理员动了
     * <b>别人的账号凭据</b>，必须留痕 —— 事后要能回答"这个号为什么突然能登了/登不上了"。
     *
     * <p><b>审计里不能出现密码</b>，哪怕是新密码的哈希：{@code reason} 由服务端写死成
     * 「管理员重置了密码」，接口也不接受"原因"字段 —— 于是"密码被顺手打进 reason"
     * 在类型层面就不可能发生（见 {@code AdminService#resetPassword}）。
     */
    public static final String ACTION_RESET_PASSWORD = "RESET_PASSWORD";
    /** 站点强制下线 */
    public static final String ACTION_OFFLINE_SITE = "OFFLINE_SITE";
    /** 同意站点的重新上线申请（重新发布） */
    public static final String ACTION_APPROVE_REPUBLISH = "APPROVE_REPUBLISH";
    /** 驳回站点的重新上线申请（可选地覆盖下线原因） */
    public static final String ACTION_REJECT_REPUBLISH = "REJECT_REPUBLISH";

    /** 目录：新建 / 修改 / 删除引擎 */
    public static final String ACTION_CREATE_ENGINE = "CREATE_ENGINE";
    public static final String ACTION_UPDATE_ENGINE = "UPDATE_ENGINE";
    public static final String ACTION_DELETE_ENGINE = "DELETE_ENGINE";

    /** 目录：新建 / 修改 / 删除模型 */
    public static final String ACTION_CREATE_MODEL = "CREATE_MODEL";
    public static final String ACTION_UPDATE_MODEL = "UPDATE_MODEL";
    public static final String ACTION_DELETE_MODEL = "DELETE_MODEL";

    /** 可调业务参数：改了一项设置（全平台生效，例如免费额度、站点上限） */
    public static final String ACTION_UPDATE_SETTING = "UPDATE_SETTING";

    @TableId(type = IdType.INPUT)
    private String id;

    /** 操作人（管理员） */
    private String actorId;

    private String actorName;

    private String action;

    /** USER | SITE | ENGINE | MODEL | SETTING */
    private String targetType;

    private String targetId;

    /** 目标的可读标识（邮箱 / 站点名 / 引擎名 / 模型名），便于事后排查 */
    private String targetLabel;

    /** 操作原因：管理员填写；目录变更时由服务端自动写成"改了哪些关键字段" */
    private String reason;

    @TableField(typeHandler = InstantTypeHandler.class)
    private Instant createdAt = Timestamps.now();
}
