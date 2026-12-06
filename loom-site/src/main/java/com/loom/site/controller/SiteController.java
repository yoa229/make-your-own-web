package com.loom.site.controller;

import com.loom.agent.dto.AgentDtos;
import com.loom.common.api.ApiResponse;
import com.loom.site.dto.SiteDtos;
import com.loom.site.service.SitePreviewService;
import com.loom.site.service.SiteService;
import com.loom.site.service.SiteSessionService;
import com.loom.user.model.User;
import com.loom.user.service.AuthService;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.validation.Valid;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.io.IOException;
import java.util.List;
import java.util.Map;

/**
 * 站点管理。所有接口都要求登录，并且校验站点归属。
 *
 * <p>注意：<b>没有</b> {@code GET /s/{slug}/} —— 已发布站点由 Nginx 直接读
 * {@code data/deploy/s/{slug}/} 下发，不经过后端。
 */
@RestController
@RequestMapping("/api/sites")
public class SiteController {

    private final AuthService authService;
    private final SiteService sites;
    private final SiteSessionService siteSessions;
    private final SitePreviewService previews;

    public SiteController(
            AuthService authService,
            SiteService sites,
            SiteSessionService siteSessions,
            SitePreviewService previews
    ) {
        this.authService = authService;
        this.sites = sites;
        this.siteSessions = siteSessions;
        this.previews = previews;
    }

    @GetMapping
    public ApiResponse<List<SiteDtos.SiteView>> list() {
        User user = authService.requireCurrent();
        return ApiResponse.ok(sites.listOwned(user.getId()));
    }

    @PostMapping
    public ApiResponse<SiteDtos.CreatedSite> create(
            @Valid @RequestBody SiteDtos.CreateSiteRequest body
    ) {
        User user = authService.requireCurrent();
        return ApiResponse.ok(sites.create(user, body));
    }

    @GetMapping("/{id}")
    public ApiResponse<SiteDtos.SiteView> get(@PathVariable String id) {
        User user = authService.requireCurrent();
        return ApiResponse.ok(sites.view(user.getId(), id));
    }

    @PatchMapping("/{id}")
    public ApiResponse<SiteDtos.SiteView> update(
            @PathVariable String id,
            @Valid @RequestBody SiteDtos.UpdateSiteRequest body
    ) {
        User user = authService.requireCurrent();
        return ApiResponse.ok(sites.update(user.getId(), id, body));
    }

    @DeleteMapping("/{id}")
    public ApiResponse<Map<String, Boolean>> delete(@PathVariable String id) {
        User user = authService.requireCurrent();
        sites.delete(user.getId(), id);
        return ApiResponse.ok(Map.of("deleted", true));
    }

    // ------------------------------------------------------------ 发布

    @PostMapping("/{id}/publish")
    public ApiResponse<SiteDtos.SiteView> publish(@PathVariable String id) {
        User user = authService.requireCurrent();
        return ApiResponse.ok(sites.publish(user.getId(), id));
    }

    @PostMapping("/{id}/unpublish")
    public ApiResponse<SiteDtos.SiteView> unpublish(@PathVariable String id) {
        User user = authService.requireCurrent();
        return ApiResponse.ok(sites.unpublish(user.getId(), id));
    }

    /**
     * 申请重新上线（被管理员下线的站点）。
     *
     * <p>body 可以整个不带 —— 说明是可选的。申请不改状态：站点仍然 BLOCKED，
     * 等管理员在后台审批。审批接口见 {@code POST /api/admin/sites/{id}/approve-republish}。
     */
    @PostMapping("/{id}/request-republish")
    public ApiResponse<SiteDtos.SiteView> requestRepublish(
            @PathVariable String id,
            @Valid @RequestBody(required = false) SiteDtos.RequestRepublishRequest body
    ) {
        User user = authService.requireCurrent();
        return ApiResponse.ok(sites.requestRepublish(
                user.getId(), id, body == null ? null : body.note()));
    }

    /**
     * 撤回重新上线申请。
     *
     * <p>把排队中的申请收回（清空 {@code republish_requested_at} / {@code republish_note}），
     * 站点<b>仍是 BLOCKED</b> —— 撤回不是解封。
     *
     * <p>没有待处理的申请时返回 409 {@code SITE_NO_REPUBLISH_REQUEST}：
     * 重复撤回、或管理员已经处理完之后再撤回，都是"没有可撤的东西"。
     */
    @DeleteMapping("/{id}/request-republish")
    public ApiResponse<SiteDtos.SiteView> withdrawRepublishRequest(@PathVariable String id) {
        User user = authService.requireCurrent();
        return ApiResponse.ok(sites.withdrawRepublishRequest(user.getId(), id));
    }

    // ------------------------------------------------------------ 版本

    @GetMapping("/{id}/versions")
    public ApiResponse<List<SiteDtos.VersionView>> versions(@PathVariable String id) {
        User user = authService.requireCurrent();
        return ApiResponse.ok(sites.versions(user.getId(), id));
    }

    @PostMapping("/{id}/rollback")
    public ApiResponse<List<SiteDtos.VersionView>> rollback(
            @PathVariable String id,
            @Valid @RequestBody SiteDtos.RollbackRequest body
    ) {
        User user = authService.requireCurrent();
        return ApiResponse.ok(sites.rollback(user.getId(), id, body.sha()));
    }

    // ------------------------------------------------------------ 会话（一个站点多个会话）

    /**
     * 站点下的会话列表，<b>最近更新的在前</b>。
     *
     * <p>一个站点可以有多个会话，它们共用同一个工作目录；{@code running} 说明哪一条正在跑
     * （同一站点最多一条），{@code main} 说明哪一条是站点的默认会话。前端拿它渲染铸造台顶部
     * 的会话切换器与站点详情里的会话列表，不需要再逐条查会话详情。
     */
    @GetMapping("/{id}/sessions")
    public ApiResponse<List<SiteDtos.SiteSessionView>> sessions(@PathVariable String id) {
        User user = authService.requireCurrent();
        return ApiResponse.ok(siteSessions.list(user.getId(), id));
    }

    /**
     * 给这个站点新建一个会话。
     *
     * <p>body 可以整个不带（{@code title} 是可选的）：不传就按"这个站点的第几个会话"起名，
     * 例如「第 2 次改动」。引擎 / 模型 / 系统提示词继承主会话，
     * <b>不改 {@code sites.main_session_id}</b>，也不重新初始化工作区 ——
     * 新会话面对的就是原来的目录与 Git 历史。
     *
     * <p>403 = 站点是别人的；404 = 站点不存在或已删除。
     */
    @PostMapping("/{id}/sessions")
    public ApiResponse<AgentDtos.SessionView> createSession(
            @PathVariable String id,
            @Valid @RequestBody(required = false) SiteDtos.CreateSessionRequest body
    ) {
        User user = authService.requireCurrent();
        return ApiResponse.ok(siteSessions.create(
                user.getId(), id, body == null ? null : body.title()));
    }

    /**
     * 这个站点现在是否在跑、在哪个会话里、跑了多久、卡在什么阶段。
     *
     * <p>{@code running=false} 时其余字段为空（<b>不是</b> 404）：前端拿它当"正常状态"。
     * 有这个接口，用户才不会在会话 B 里对着一句「这个站点正在另一个会话里运行」干瞪眼 ——
     * 他能看到是哪个会话、切过去就能停。
     */
    @GetMapping("/{id}/run")
    public ApiResponse<SiteDtos.SiteRunState> run(@PathVariable String id) {
        User user = authService.requireCurrent();
        return ApiResponse.ok(siteSessions.runState(user.getId(), id));
    }

    // ------------------------------------------------------------ 私有预览

    /**
     * 私有预览：只有所有者登录后可见。公开站点走 Nginx，不经过这里。
     */
    @GetMapping({"/{id}/preview", "/{id}/preview/**"})
    public void preview(
            @PathVariable String id,
            HttpServletRequest request,
            HttpServletResponse response
    ) throws IOException {
        User user = authService.requireCurrent();
        sites.owned(user.getId(), id);
        previews.serve(id, previewPath(request, id), response);
    }

    private static String previewPath(HttpServletRequest request, String siteId) {
        String prefix = "/api/sites/" + siteId + "/preview/";
        String uri = request.getRequestURI();
        if (uri.equals("/api/sites/" + siteId + "/preview")) {
            return "index.html";
        }
        return uri.startsWith(prefix) ? uri.substring(prefix.length()) : "index.html";
    }
}
