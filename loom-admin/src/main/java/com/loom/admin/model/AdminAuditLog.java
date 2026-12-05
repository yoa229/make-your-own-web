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
    /** 强制下线（吊销会话） */
    public static final String ACTION_FORCE_LOGOUT = "FORCE_LOGOUT";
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
