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
 *   <li>{@code 4xxxx} Agent / 平台开关 —— Agent/模型目录、会话、运行、目录维护，
 *       以及被管理员<b>关掉</b>的功能入口（如自助注册）</li>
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

    /**
     * 改密码时"当前密码"填错了。
     *
     * <p><b>400 而不是 401</b>，这一点是刻意的：本项目里 401 的含义是
     * 「没登录 / 会话已失效」—— 前端看到 401 会清掉 CSRF 缓存并把人送回登录页
     * （见 {@code lib/api.ts}）。而当前密码填错恰恰说明这人<b>正登录着</b>，
     * 用 401 会把他莫名其妙踢回登录页，也把一次"输错了"说成一次"会话没了"。
     *
     * <p>消息固定为「当前密码不正确」：不区分"用户不存在"之类的细节，
     * 也就没有可利用的枚举信息（何况这个接口本来就要求已登录）。
     */
    CURRENT_PASSWORD_WRONG(20006, HttpStatus.BAD_REQUEST, "当前密码不正确"),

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

    /**
     * {@code kind='cli'} 的引擎在<b>这台机器上</b>找不到它的 harness 可执行文件。
     *
     * <p>刻意和 {@link #KEY_NOT_CONFIGURED} 分开：那个是"没配 Key"，这个是"没装程序"。
     * 用错码会让用户去设置页填 Key —— 而真正该做的是装 harness（或让管理员改命令）。
     * <b>不允许</b>降级成"直接调模型 API"：那会用一把 Key 悄悄跑出结果，
     * 让用户以为 harness 装好了。
     */
    HARNESS_NOT_INSTALLED(40012, HttpStatus.BAD_REQUEST, "这个引擎的 harness 还没安装"),

    /**
     * 外部 harness 动了<b>站点目录之外</b>的文件。
     *
     * <p>和 {@link #RUN_FAILED} 分开：那个是"harness 自己失败了"，这个是
     * "harness 越界了"。用错码会把一次安全事故说成一次普通的运行失败，
     * 管理员就不会去查是哪个引擎、动的是哪些文件。
     *
     * <p>500 而不是 400：用户没有做错任何事 —— 错误在服务器上的外部进程。
     */
    HARNESS_OUTSIDE_WRITE(40013, HttpStatus.INTERNAL_SERVER_ERROR,
            "外部 harness 修改了站点目录之外的文件"),

    /**
     * 请求停止，但这一刻已经没有在跑的任务了（{@code POST /api/sessions/{id}/run/cancel}）。
     *
     * <p>和 {@link #RUN_ALREADY_ACTIVE} 互为镜像：那个是"想开始却没有空闲"，
     * 这个是"想停下却已经结束"。两者都是 409 —— 冲突点在会话的运行状态，不是参数写错。
     *
     * <p>它<b>不是</b>失败：多半是运行刚好在这几百毫秒里跑完了（前端轮询间隔就是 1.5 秒）。
     * 前端拿到它应当当作"已经停了"处理，而不是弹一个红色错误。
     */
    RUN_NOT_ACTIVE(40015, HttpStatus.CONFLICT, "当前没有正在运行的任务"),

    /**
     * 这个站点正在<b>另一个会话</b>里运行（{@code POST /api/sessions/{id}/messages}）。
     *
     * <p>一个站点可以有很多会话，但它们<b>共用同一个工作目录</b>（{@code workspaces/{siteId}/}
     * 下的 {@code public/} 与 {@code .git}）。两个会话同时跑，就是两个 harness 同时生成页面、
     * 同时提交 —— 文件互相覆盖、Git 索引冲突，最后谁也说不清产物是谁写的。
     * 所以互斥的粒度是<b>站点</b>，不是会话。
     *
     * <p>和 {@link #RUN_ALREADY_ACTIVE} 严格区分：那个是"<b>这个会话</b>上一轮还没跑完"，
     * 这个是"<b>这个站点</b>被另一个会话占着" —— 用户要做的事完全不同：
     * 前者等它（或就地停止），后者要么等、要么切到那个会话去停。消息里带被占用会话的
     * 标题与已跑秒数，并且说的是"另一个会话"，不然用户会以为是自己刚发的那一句出问题了。
     */
    SITE_BUSY(40016, HttpStatus.CONFLICT, "这个站点正在另一个会话里运行"),

    /**
     * 这条消息带了图片，但当前模型<b>不支持识图</b>（{@code models.supports_vision = 0}）。
     *
     * <p>为什么<b>不</b>悄悄把图片丢掉、或者把它当成一段文字发出去：
     * 用户传了图是<b>明确意图</b>（"看这张图改一下"）。静默丢掉会让模型回答得驴唇不对马嘴，
     * 而用户完全不知道图片根本没送到 —— 那种"看起来成功了"的失败最难排查。
     * 所以宁可当场拒绝，并把「换模型」和「去掉图片」两条出路都写进消息里。
     *
     * <p>400 而不是 403：这不是权限问题，是<b>所选的模型没有这个能力</b>
     * （同一份 Key、同一个用户，换个模型就成立）。400 让前端能把它当成
     * "这次请求不成立"直接展示，而不是去登录页或设置页绕一圈。
     */
    MODEL_NO_VISION(40017, HttpStatus.BAD_REQUEST, "这个模型不支持识图"),

    /**
     * 图片不存在，或<b>不属于</b>调用者的会话（{@code GET /api/attachments/{id}}）。
     *
     * <p>两种情况给<b>同一个</b>错误：区分它们就等于告诉别人某个 id 是存在的。
     * 这与 {@link #SESSION_NOT_FOUND} 对"别人的会话"和"没有这个会话"用同一个口径
     * 是同一套理由。
     *
     * <p>404 而不是 403：图片地址是<b>内容地址</b>，不是权限地址；
     * 403 会让人以为"这台服务器上有这张图，只是我没权限"，从而反复重试。
     */
    ATTACHMENT_NOT_FOUND(40018, HttpStatus.NOT_FOUND, "图片不存在"),

    /**
     * 上传的图片不合法：太大、格式不认识、或者这个会话攒的未发送图片已经到上限。
     *
     * <p>具体原因写进 message（"这张图 9.2 MB，上限 8 MB" / "只支持 JPEG、PNG、GIF、WebP"）
     * —— 只说一句"图片不合法"，用户只能靠猜。
     *
     * <p><b>判定依据是文件头，不是扩展名、也不是声明的 content-type</b>：
     * 两者都是客户端说了算的，把一段文本改名成 {@code .png} 就能绕过。
     */
    ATTACHMENT_INVALID(40019, HttpStatus.BAD_REQUEST, "图片不合法"),

    // ---------------- 4xxxx 平台开关（管理员关掉的功能入口）
    /**
     * 自助注册被管理员关掉了（设置项 {@code registration.enabled=false}，默认就是关）。
     *
     * <p>为什么<b>不</b>复用 {@link #FORBIDDEN} / {@link #PARAM_INVALID}：
     * 调用方没有做错任何事 —— 参数没错、也没越权，只是这个入口被平台关掉了。
     * 用 {@code PARAM_INVALID} 会让人去翻注册表单，而真正该做的是找管理员建账号。
     * 消息里必须写清"谁能打开它、现在该做什么"，否则用户只会反复重试。
     *
     * <p>403 而不是 404：接口是存在的、只是不开放。404 会让前端以为是路径写错，
     * 也会让人以为"以后也不会有了"。
     */
    REGISTRATION_CLOSED(40014, HttpStatus.FORBIDDEN,
            "自助注册已关闭（管理员可以在平台设置里打开）。需要账号请联系管理员创建。"),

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
