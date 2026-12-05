package com.loom.common.api;

import org.springframework.http.HttpStatus;

/**
 * 全站错误码。
 *
 * <p>分段约定：
 * <ul>
 *   <li>{@code 1xxxx} 通用 —— 参数、权限、路径、内部错误</li>
 *   <li>{@code 2xxxx} 用户 —— 注册登录、账号状态、会话失效</li>
 *   <li>{@code 3xxxx} 网站 —— 站点、配额、状态机</li>
 *   <li>{@code 4xxxx} Agent —— Agent/模型目录、会话、运行</li>
 *   <li>{@code 5xxxx} 部署 —— 产物校验、发布</li>
 *   <li>{@code 6xxxx} 密钥与额度 —— API Key、平台免费 token 额度</li>
 * </ul>
 */
public enum ErrorCode {

    // ---------------- 1xxxx 通用
    PARAM_INVALID(10001, HttpStatus.BAD_REQUEST, "参数不合法"),
    INTERNAL_ERROR(10002, HttpStatus.INTERNAL_SERVER_ERROR, "服务器内部错误"),
    UNAUTHORIZED(10003, HttpStatus.UNAUTHORIZED, "请先登录"),
    FORBIDDEN(10004, HttpStatus.FORBIDDEN, "没有权限执行此操作"),
    PATH_INVALID(10005, HttpStatus.BAD_REQUEST, "非法路径"),
    NOT_FOUND(10006, HttpStatus.NOT_FOUND, "资源不存在"),

    // ---------------- 2xxxx 用户
    EMAIL_TAKEN(20001, HttpStatus.CONFLICT, "这个邮箱已经注册过了"),
    BAD_CREDENTIALS(20002, HttpStatus.UNAUTHORIZED, "邮箱或密码不正确"),
    ACCOUNT_SUSPENDED(20003, HttpStatus.FORBIDDEN, "账号已被暂停"),
    SESSION_REVOKED(20004, HttpStatus.UNAUTHORIZED, "登录状态已失效，请重新登录"),
    USER_NOT_FOUND(20005, HttpStatus.NOT_FOUND, "用户不存在"),

    // ---------------- 3xxxx 网站
    SITE_NOT_FOUND(30001, HttpStatus.NOT_FOUND, "站点不存在"),
    SITE_QUOTA_EXCEEDED(30002, HttpStatus.CONFLICT, "站点位置已用完，删除一个站点后可继续创建"),
    SITE_NOT_READY(30003, HttpStatus.CONFLICT, "网站还没准备好，先和 Agent 对话生成一版再发布"),
    SITE_ALREADY_PUBLISHED(30004, HttpStatus.CONFLICT, "站点已经发布过了"),

    /**
     * 站点被管理员下线，作者不能自己发布。
     *
     * <p>和 {@link #SITE_NOT_READY} 严格区分：那个是"还没生成过产物"，这个是
     * "产物可能在、但被管理员拿掉了"。用错码会让作者以为是自己没跑 Agent，
     * 于是去和模型较劲 —— 真正该做的是看下线原因、提交重新上线申请。
     * 具体的下线原因写进消息里，站点详情（{@code SiteView.offlineReason}）也有同一份。
     */
    SITE_BLOCKED(30005, HttpStatus.FORBIDDEN, "该站点已被管理员下线，你可以提交重新上线申请"),

    /** 重新上线申请已经在队列里，等管理员处理（重复提交没有意义） */
    SITE_REPUBLISH_PENDING(30006, HttpStatus.CONFLICT, "已经提交过申请，请等待管理员处理"),

    /** 站点不在下线状态：没有申请的必要（也避免把正常站点塞进管理员的审核队列） */
    SITE_REPUBLISH_NOT_BLOCKED(30007, HttpStatus.CONFLICT, "站点当前不在下线状态，不需要申请"),

    /**
     * 没有待处理的重新上线申请，撤不回来。
     *
     * <p>和 {@link #SITE_REPUBLISH_PENDING} 互为镜像：那个说"已经申请过了"，
     * 这个说"还没申请（或已经被管理员处理掉了）"。两者都是 409 —— 冲突点在于
     * 站点当前的状态，而不是参数写错了。
     */
    SITE_NO_REPUBLISH_REQUEST(30008, HttpStatus.CONFLICT, "没有待处理的重新上线申请"),

    // ---------------- 4xxxx Agent
    AGENT_UNKNOWN(40001, HttpStatus.BAD_REQUEST, "未知的 Agent"),
    MODEL_UNKNOWN(40002, HttpStatus.BAD_REQUEST, "未知的模型"),
    MODEL_UNSUPPORTED(40003, HttpStatus.BAD_REQUEST, "这个 Agent 不支持所选模型"),
    RUN_ALREADY_ACTIVE(40004, HttpStatus.CONFLICT, "上一轮还在运行，请等它结束或先取消"),
    RUN_TIMEOUT(40005, HttpStatus.REQUEST_TIMEOUT, "运行超时，已终止"),
    SESSION_NOT_FOUND(40006, HttpStatus.NOT_FOUND, "会话不存在"),
    RUN_CANCELLED(40008, HttpStatus.OK, "运行已取消"),
    RUN_FAILED(40009, HttpStatus.INTERNAL_SERVER_ERROR, "运行失败"),

    // ---------------- 4xxxx 目录管理（管理员后台维护引擎 / 模型）
    CATALOG_ID_TAKEN(40010, HttpStatus.CONFLICT, "这个标识已被占用，请换一个"),
    CATALOG_IN_USE(40011, HttpStatus.CONFLICT, "仍被会话引用，确认后可用 force=true 强制删除"),

    // ---------------- 5xxxx 部署
    DEPLOY_FAILED(50001, HttpStatus.INTERNAL_SERVER_ERROR, "发布失败"),
    ARTIFACT_INVALID(50002, HttpStatus.BAD_REQUEST, "站点产物校验不通过"),
    DEPLOY_NOT_FOUND(50003, HttpStatus.NOT_FOUND, "部署记录不存在"),

    // ---------------- 6xxxx 密钥 / 额度
    KEY_NOT_CONFIGURED(60001, HttpStatus.BAD_REQUEST, "还没有可用的 API Key，请先在设置里添加"),
    KEY_DECRYPT_FAILED(60002, HttpStatus.INTERNAL_SERVER_ERROR, "API Key 解密失败"),
    KEY_ENCRYPT_UNAVAILABLE(60003, HttpStatus.INTERNAL_SERVER_ERROR, "服务端未配置加密主密钥"),

    /**
     * 平台免费 token 额度用尽（只针对 {@code category='system'} 的模型）。
     * <p>429 而不是 403：额度是"按量"的限制，不是权限不足；用户加了自己的模型就能继续跑。
     */
    FREE_QUOTA_EXHAUSTED(60004, HttpStatus.TOO_MANY_REQUESTS, "平台免费额度已用完");

    private final int code;
    private final HttpStatus status;
    private final String defaultMessage;

    ErrorCode(int code, HttpStatus status, String defaultMessage) {
        this.code = code;
        this.status = status;
        this.defaultMessage = defaultMessage;
    }

    public int code() {
        return code;
    }

    public HttpStatus status() {
        return status;
    }

    public String defaultMessage() {
        return defaultMessage;
    }
}
