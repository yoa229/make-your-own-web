package com.loom.site.controller;

import com.loom.common.api.ApiResponse;
import com.loom.site.dto.SiteDtos;
import com.loom.site.service.SitePreviewService;
import com.loom.site.service.SiteService;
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
    private final SitePreviewService previews;

    public SiteController(AuthService authService, SiteService sites, SitePreviewService previews) {
        this.authService = authService;
        this.sites = sites;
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
