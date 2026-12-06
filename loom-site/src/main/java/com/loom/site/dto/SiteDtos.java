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

    /**
     * 给已有站点新建一个会话（{@code POST /api/sites/{id}/sessions}）。
     *
     * <p>{@code title} 可以不传：后端按"这个站点的第几个会话"起一个（例如「第 2 次改动」）。
     * 引擎 / 模型 / 系统提示词一律<b>继承主会话</b> —— 同一个站点、同一个工作目录，
     * 换一套引擎没有意义，用户在这里要的只是"再开一个话题"。
     */
    public record CreateSessionRequest(
            @Size(max = 60, message = "会话标题最长 60 字") String title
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

    /**
     * 站点下的一个会话（{@code GET /api/sites/{id}/sessions} 的一行）。
     *
     * <p>一个站点可以有多个会话，它们<b>共用同一个工作目录</b>（{@code public/} + {@code .git}），
     * 所以列表里除了"这个会话聊了什么"，还要一眼看出两件事：
     * <ul>
     *   <li>{@code running} —— 它现在是不是正在跑。同一站点<b>同时只能有一个</b>
     *       （站点锁，见 {@code RunRegistry#acquireSite}），所以列表里最多一条是 {@code true}；</li>
     *   <li>{@code main} —— 它就是站点的<b>默认会话</b>（{@code sites.main_session_id}）。
     *       新建会话<b>不会</b>改变这个字段：主会话是"这个站点从哪儿开始"的记录。</li>
     * </ul>
     *
     * <p>{@code contextUsed} 也在这里返回（和会话详情同一个口径：最近一次模型调用的
     * token 数），否则切换器上只能显示"累计花了多少"，看不到"上下文占了多少"。
     *
     * @param messageCount 这个会话里有多少条消息（用户 + Agent 各算一条）
     * @param tokens       累计 token（额度口径，只增不减）
     * @param contextUsed  上下文占用（最近一次模型调用的 token 数）；{@code 0} = 还没跑过
     */
    public record SiteSessionView(
            String id,
            String title,
            String agentId,
            String modelId,
            int messageCount,
            int tokens,
            int contextUsed,
            boolean running,
            boolean main,
            String createdAt,
            String updatedAt
    ) {
        public static SiteSessionView of(
                com.loom.agent.model.ChatSession session,
                long messageCount,
                boolean running,
                boolean main
        ) {
            return new SiteSessionView(
                    session.getId(),
                    session.getTitle(),
                    session.getAgentId(),
                    session.getModelId(),
                    (int) Math.min(Integer.MAX_VALUE, messageCount),
                    session.getTokens(),
                    session.getContextUsed(),
                    running,
                    main,
                    iso(session.getCreatedAt()),
                    iso(session.getUpdatedAt()));
        }

        private static String iso(java.time.Instant instant) {
            return instant == null ? null : instant.toString();
        }
    }

    /**
     * 这个站点现在在跑什么（{@code GET /api/sites/{id}/run}）。
     *
     * <p>为什么单开一个接口：一个站点可以有多个会话，用户手上的页面只盯着<b>自己那一个</b>，
     * 而"这个目录正被谁写"是<b>站点</b>级别的事实。没有它，用户在会话 B 里只会撞上
     * 一句「这个站点正在另一个会话里运行」，却不知道那个会话叫什么、跑了多久、
     * 该去哪个页面把它停掉。
     *
     * <p>空闲时返回 {@code running=false} 且其余字段为空（**不是** 404）：
     * 前端拿它当"正常状态"，少一种分支要处理。
     *
     * @param sessionId      占着这个站点的会话 id；空闲时为 null
     * @param sessionTitle   那个会话的标题（用户据此知道该切到哪儿）；空闲时为 null
     * @param startedAt      开始时间（ISO-8601）；空闲时为 null
     * @param elapsedSeconds 已经跑了多少秒
     * @param phase          当前阶段（{@code sink.status(...)} 的原文）；还没报过时为 null
     */
    public record SiteRunState(
            boolean running,
            String sessionId,
            String sessionTitle,
            String startedAt,
            long elapsedSeconds,
            String phase
    ) {
        /** 这个站点没在跑：字段全空 */
        public static SiteRunState idle() {
            return new SiteRunState(false, null, null, null, 0L, null);
        }
    }

    /** 创建站点的返回：站点 + 会话 id（前端拿它跳铸造台） */
    public record CreatedSite(SiteView site, String sessionId) {
    }
}
