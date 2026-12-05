package com.loom.site.model;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import com.fasterxml.jackson.annotation.JsonIgnore;
import com.loom.common.repository.Identifiable;
import com.loom.common.repository.InstantTypeHandler;
import com.loom.common.util.Timestamps;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.Instant;

/**
 * 站点。落地在 {@code sites} 表。
 *
 * <p>可见性不单独存字段：<b>"公开"就是 {@code status == PUBLISHED} 的结果</b>。
 * 这样不会出现"标了公开但没部署成功"的中间态。创建时用户选的"先私有 / 直接公开"
 * 落在 {@link #autoPublish}，只影响首次 AI 运行完成后是否自动发布。
 *
 * <p>{@code category} 存的是分类的<b>中文 label</b>（历史数据如此），
 * 分类本身是 {@code categories} 表里的数据，见 {@link SiteCategory} 与
 * {@link com.loom.site.service.CategoryService}。
 */
@Data
@NoArgsConstructor
@TableName(value = "sites", autoResultMap = true)
public class Site implements Identifiable {

    @TableId(type = IdType.INPUT)
    private String id;

    private String ownerId;

    private String name;

    /** 全局唯一，分配后不再变更（避免已分享的链接失效） */
    private String slug;

    /**
     * 一句话简介。
     *
     * <p><b>不由系统编</b>：建站时留 {@code null}（列本来就可空），
     * 之后要么用户自己在编辑里填，要么由真实模型根据 {@link #description} 生成。
     */
    private String tagline;

    /** 用户建站时填的那句话，是站点唯一的内容来源 */
    private String description = "";

    /** 分类 label，对应 {@code categories.label} */
    private String category = "个人作品";

    private SiteStatus status = SiteStatus.DRAFT;

    /** 创建时"直接公开"的意图 */
    private boolean autoPublish = false;

    /** 主会话 id（普通字符串，不持有 Agent 模块的实体，避免强耦合） */
    private String mainSessionId;

    /** 每次成功发布 +1 */
    private int deployVersion = 0;

    private long visits = 0;

    @TableField(typeHandler = InstantTypeHandler.class)
    private Instant createdAt = Timestamps.now();

    @TableField(typeHandler = InstantTypeHandler.class)
    private Instant updatedAt = Timestamps.now();

    @TableField(typeHandler = InstantTypeHandler.class)
    private Instant publishedAt;

    // ------------------------------------------------------------ 下线 / 重新上线申请
    //
    // 下线是管理员对作者做的动作，所以"为什么下线"必须跟着站点走：
    // 只写审计表的话，作者在站点详情里永远看不到原因，只能看到自己"不能发布"。

    /** 被管理员下线时填写的原因；作者在站点详情里看到的就是这一条 */
    private String offlineReason;

    /** 被下线的时间 */
    @TableField(typeHandler = InstantTypeHandler.class)
    private Instant offlineAt;

    /**
     * 作者申请重新上线的时间。
     *
     * <p><b>非 NULL 就等于"待审核"</b> —— 队列状态不另建字段，避免两个字段互相打架。
     * 管理员同意 / 驳回之后清空。
     */
    @TableField(typeHandler = InstantTypeHandler.class)
    private Instant republishRequestedAt;

    /** 作者申请时写的说明（可选，最长 200 字） */
    private String republishNote;

    /** 软删除标记 */
    @TableField(typeHandler = InstantTypeHandler.class)
    private Instant deletedAt;

    /**
     * 派生属性，<b>不是列</b>。
     *
     * <p>不用加 {@code @TableField(exist = false)}：MyBatis-Plus 只映射<b>字段</b>，
     * 而 {@code isDeleted()} 是方法，扫描时根本看不到它；而且 {@code @TableField}
     * 的 {@code @Target} 只有 {@code FIELD}，标在方法上无法编译。
     * <p>
     * 保留 {@link JsonIgnore}：Jackson 会把 {@code isXxx()} 也识别成属性，
     * 不屏蔽的话序列化结果里会多出 {@code "deleted": true} / {@code "live": true}
     * 这种冗余字段。和 {@code User.isAdmin()} 是同一类坑。
     */
    @JsonIgnore
    public boolean isDeleted() {
        return deletedAt != null;
    }

    /** 已公开且已部署 —— 这是"能被访问 / 能进网站中心"的判定 */
    @JsonIgnore
    public boolean isLive() {
        return status == SiteStatus.PUBLISHED && deletedAt == null;
    }

    /** 已经提交过重新上线申请，正在等管理员处理 */
    @JsonIgnore
    public boolean isRepublishPending() {
        return republishRequestedAt != null;
    }
}
