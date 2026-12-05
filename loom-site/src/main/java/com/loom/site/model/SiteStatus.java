package com.loom.site.model;

/**
 * 站点状态机。这是"能不能访问 / 能不能进网站中心"的唯一权威。
 *
 * <pre>
 * 创建 ──▶ DRAFT ──首次运行完成──▶ READY ──发布成功──▶ PUBLISHED
 *          │不可发布                 │  ▲                   │
 *          │                        │  └──── 取消公开 ──────┘
 *          └────── 删除 ────────────┴──▶ DELETED
 * 任意状态 ──管理员强制下线──▶ BLOCKED ──管理员同意重新上线──▶ PUBLISHED
 * </pre>
 *
 * <p>注意 {@link #BLOCKED} 的特殊性：它<b>不能</b>由作者自己解开。
 * 作者能做的是提交"重新上线申请"（{@code sites.republish_requested_at}），
 * 由管理员审批。所以 {@link #canPublish()} 对它是 {@code false}，
 * 而 {@link #canRequestRepublish()} 只有它是 {@code true}。
 */
public enum SiteStatus {

    /** 已创建，尚未跑过 AI；不可发布 */
    DRAFT("草稿", "draft"),

    /** 跑过一次，可预览，未公开 */
    READY("待发布", "ready"),

    /** 已发布并部署，可通过 URL 访问、出现在网站中心 */
    PUBLISHED("已公开", "running"),

    /** 被管理员下线；产物已撤除 */
    BLOCKED("已下线", "blocked"),

    /** 软删除 */
    DELETED("已删除", "draft");

    private final String label;

    /** 界面上的语义色调，对应前端既有色板：draft / ready / running / blocked */
    private final String tone;

    SiteStatus(String label, String tone) {
        this.label = label;
        this.tone = tone;
    }

    /** 中文展示名。前端的文案映射应该从这里取，不要再维护一份。 */
    public String label() {
        return label;
    }

    public String tone() {
        return tone;
    }

    /** 可以发布的状态（BLOCKED 不在其中：被下线的站点只能走管理员审批） */
    public boolean canPublish() {
        return this == READY || this == PUBLISHED;
    }

    /** 可以提交"重新上线申请"的状态：只有被管理员下线的时候 */
    public boolean canRequestRepublish() {
        return this == BLOCKED;
    }

    /** 能否预览 */
    public boolean canPreview() {
        return this != DELETED;
    }
}
