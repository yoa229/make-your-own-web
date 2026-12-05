package com.loom.deploy.model;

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
 * 一条部署记录。落地在 {@code deployments} 表。
 *
 * <p>只追加、不改写：一次发布/撤除各产生一条，便于回答"谁在什么时候把哪一版放上去了"。
 * （发布过程会先插一条 {@code DEPLOYING}，成功/失败后把同一条更新成终态 —— 那是同一次发布。）
 *
 * <p>"最新在前"按 {@code created_at} 判定。实体时间戳用
 * {@link Timestamps#now()}（同一进程内严格递增）：{@code DATETIME(3)} 的毫秒精度下，
 * 连续两次发布很可能落在同一毫秒，靠时间排序就会不稳定。
 */
@Data
@NoArgsConstructor
@TableName(value = "deployments", autoResultMap = true)
public class Deployment implements Identifiable {

    @TableId(type = IdType.INPUT)
    private String id;

    private String siteId;

    private String slug;

    /** 与站点的发布版本号对应 */
    private int version;

    /** 入口路径，例如 {@code s/my-site/index.html} */
    private String entryPath;

    /** 对外访问路径，例如 {@code /s/my-site/} */
    private String url;

    private DeployStatus status = DeployStatus.DEPLOYING;

    /** 失败原因 */
    private String message;

    private int files;

    private long bytes;

    @TableField(typeHandler = InstantTypeHandler.class)
    private Instant createdAt = Timestamps.now();

    /** 收尾时间；仍是 {@code null} 表示这次发布还在进行中 */
    @TableField(typeHandler = InstantTypeHandler.class)
    private Instant finishedAt;
}
