package com.loom.site.dto;

import com.loom.common.api.PageResult;
import com.loom.site.model.Site;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

import java.util.List;

/** 站点模块的请求 / 响应载体。 */
public final class SiteDtos {

    private SiteDtos() {
    }

    // ------------------------------------------------------------ 请求

    public record CreateSiteRequest(
            @NotBlank(message = "站点名称不能为空")
            @Size(max = 40, message = "站点名称最长 40 字") String name,

            @NotBlank(message = "请用一句话描述你想做什么")
            @Size(max = 500, message = "最多 500 字") String idea,

            @NotBlank(message = "请选择气质分类") String category,

            @NotBlank(message = "请选择 Agent") String agentId,

            @NotBlank(message = "请选择模型") String modelId,

            /** PRIVATE（先私有）| PUBLIC（直接公开） */
            String visibility
    ) {
    }

    public record UpdateSiteRequest(
            @Size(max = 40, message = "站点名称最长 40 字") String name,
            @Size(max = 120, message = "副标题最长 120 字") String tagline,
            @Size(max = 2000, message = "描述最长 2000 字") String description,
            String category
    ) {
    }

    public record RollbackRequest(
            @NotBlank(message = "请指定要回滚到的版本") String sha
    ) {
    }

    /**
     * 作者申请重新上线。
     *
     * <p>{@code note} 可空；最多 200 字（实体列 {@code VARCHAR(255)}，留出余量）。
     * 整个 body 也可以不带 —— 申请本身不需要任何参数。
     */
    public record RequestRepublishRequest(
            @Size(max = 200, message = "说明最长 200 字") String note
    ) {
    }

    // ------------------------------------------------------------ 响应

    public record SiteView(
            String id,
            String name,
            String slug,
            String tagline,
            String description,
            String category,
            String status,
            String agentId,
            String modelId,
            String mainSessionId,
            String url,
            String previewUrl,
            String ownerId,
            int deployVersion,
            long visits,
            String createdAt,
            String updatedAt,
            String publishedAt,
            /** 被管理员下线的原因；未被下线时为 null */
            String offlineReason,
            /** 被下线的时间 */
            String offlineAt,
            /** 作者申请重新上线的时间；非 null 表示待管理员审核 */
            String republishRequestedAt,
            /** 作者申请时的说明 */
            String republishNote
    ) {
        public static SiteView of(Site site) {
            return of(site, null, null);
        }

        public static SiteView of(Site site, String agentId, String modelId) {
            return new SiteView(
                    site.getId(),
                    site.getName(),
                    site.getSlug(),
                    site.getTagline(),
                    site.getDescription(),
                    site.getCategory(),
                    site.getStatus().name(),
                    agentId,
                    modelId,
                    site.getMainSessionId(),
                    "/s/" + site.getSlug() + "/",
                    "/api/sites/" + site.getId() + "/preview/",
                    site.getOwnerId(),
                    site.getDeployVersion(),
                    site.getVisits(),
                    iso(site.getCreatedAt()),
                    iso(site.getUpdatedAt()),
                    iso(site.getPublishedAt()),
                    site.getOfflineReason(),
                    iso(site.getOfflineAt()),
                    iso(site.getRepublishRequestedAt()),
                    site.getRepublishNote()
            );
        }

        private static String iso(java.time.Instant instant) {
            return instant == null ? null : instant.toString();
        }
    }

    /** 网站中心卡片：字段精简，不含内部 id 之外的敏感信息 */
    public record PublicSiteView(
            String id,
            String name,
            String slug,
            String tagline,
            String description,
            String category,
            String url,
            long visits,
            String publishedAt,
            String ownerName
    ) {
        public static PublicSiteView of(Site site, String ownerName) {
            return new PublicSiteView(site.getId(), site.getName(), site.getSlug(),
                    site.getTagline(), site.getDescription(), site.getCategory(),
                    "/s/" + site.getSlug() + "/", site.getVisits(),
                    site.getPublishedAt() == null ? null : site.getPublishedAt().toString(),
                    ownerName);
        }
    }

    /**
     * 网站中心的统计。
     *
     * @param publicSites 全站已公开站点数（<b>不受</b>分页与分类筛选影响）
     * @param runsToday   最近 24 小时内被更新过的站点数（"今天有多少站点在动"）
     */
    public record CenterStats(long publicSites, long runsToday) {
    }

    /**
     * 网站中心的一页：分页字段与 {@code PageResult} 完全一致，外面多挂一份<b>全站</b>统计。
     *
     * <pre>
     * { "items": [...], "total": 8, "page": 0, "size": 20, "pages": 1,
     *   "stats": { "publicSites": 8, "runsToday": 3 } }
     * </pre>
     *
     * <p>为什么不是 {@code {page: {...}, stats: {...}}}：前端列表与分页条要读的字段
     * 与"管理端列表"是同一套（{@code items/total/page/size/pages}），
     * 多包一层只会让两处渲染代码分叉。
     *
     * <p>{@code stats} 的口径是<b>全站</b>：筛了"数字艺术"、翻到第 3 页，
     * 头部的"共 8 个站点"仍然是 8 —— 它是页面标题里的总量，不是当前筛选的条数。
     */
    public record CenterResponse(
            List<PublicSiteView> items,
            long total,
            int page,
            int size,
            int pages,
            CenterStats stats
    ) {
        public static CenterResponse of(PageResult<PublicSiteView> page, CenterStats stats) {
            return new CenterResponse(page.items(), page.total(), page.page(), page.size(),
                    page.pages(), stats);
        }
    }

    /** 一个 Git 提交（版本检查点） */
    public record VersionView(
            String sha,
            String shortSha,
            String message,
            String createdAt,
            int files,
            int insertions,
            int deletions
    ) {
    }

    /** 创建站点的返回：站点 + 会话 id（前端拿它跳铸造台） */
    public record CreatedSite(SiteView site, String sessionId) {
    }
}
