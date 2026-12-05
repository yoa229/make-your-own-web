package com.loom.deploy.model;

import java.time.Instant;

/**
 * 一个站点的部署概况 —— {@code deployments} 表<b>按站点聚合</b>之后的一行。
 *
 * <h3>它回答什么、不回答什么</h3>
 * 只回答"最近一次上线成没成、一共上线过几次"。
 * <b>不是版本库</b>：某一版的内容与回滚由站点的 Git 时间线负责
 * （{@code SiteVersionService} + {@code POST /api/sites/{id}/rollback}），
 * 这里连 {@code url} / {@code message} 都不带 —— 那种"每一次都摊开"的视图
 * 只会让同一个站点在列表里出现好几遍。
 *
 * <h3>REMOVED 不算一次上线</h3>
 * {@link DeployStatus#REMOVED} 只是"产物已撤除"的标记（{@code version} 是伪值 0），
 * 所以它既不参与 {@link #latestVersion()}，也不计入 {@link #deployCount()}。
 * 但"只剩 REMOVED 行"的站点仍然要有一条概况（发布过又取消公开的站点，
 * 它的部署痕迹就是那几条 REMOVED）—— 这时最新字段全是 {@code null}、次数是 0，
 * 由调用方决定怎么展示，不要在这里编一个 0 版本冒充实记录。
 *
 * @param siteId         站点 id
 * @param latestVersion  最新一条<b>非 REMOVED</b> 记录的版本号；只有 REMOVED 行时为 {@code null}
 * @param latestStatus   同上那条记录的状态；只有 REMOVED 行时为 {@code null}
 * @param files          同上那条记录的文件数；没有非 REMOVED 记录时为 0
 * @param bytes          同上那条记录的体积；没有非 REMOVED 记录时为 0
 * @param deployCount    非 REMOVED 记录数，也就是"真正上线过几次"（含失败的那次）
 * @param lastDeployedAt 同 {@code latestVersion} 那条记录的时间；只有 REMOVED 行时为 {@code null}
 */
public record SiteDeploymentSummary(
        String siteId,
        Integer latestVersion,
        DeployStatus latestStatus,
        int files,
        long bytes,
        long deployCount,
        Instant lastDeployedAt
) {

    /** 该站点有部署痕迹，但一次都还没真正上线过（只有 REMOVED 行） */
    public boolean hasNoDeploy() {
        return latestStatus == null;
    }
}
