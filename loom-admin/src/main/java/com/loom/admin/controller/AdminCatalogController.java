package com.loom.admin.controller;

import com.loom.admin.dto.AdminDtos;
import com.loom.admin.dto.CatalogAdminDtos;
import com.loom.admin.service.AdminCatalogService;
import com.loom.agent.dto.AgentDtos;
import com.loom.common.api.ApiResponse;
import com.loom.common.api.BizException;
import com.loom.common.api.ErrorCode;
import com.loom.user.model.User;
import com.loom.user.service.AuthService;
import jakarta.validation.Valid;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 引擎 / 模型目录的管理后台接口。整组路径在安全装配里要求 {@code ROLE_ADMIN}。
 *
 * <p>和面向用户的 {@code /api/agents}、{@code /api/models} 不同，这里连<b>停用</b>的条目
 * 也会返回 —— 管理端得能看见并改回来。每个写操作都会落审计记录。
 */
@RestController
@RequestMapping("/api/admin/catalog")
public class AdminCatalogController {

    private final AuthService authService;
    private final AdminCatalogService catalog;

    public AdminCatalogController(AuthService authService, AdminCatalogService catalog) {
        this.authService = authService;
        this.catalog = catalog;
    }

    // ------------------------------------------------------------ 查询

    @GetMapping
    public ApiResponse<CatalogAdminDtos.CatalogView> overview() {
        requireAdmin();
        return ApiResponse.ok(catalog.overview());
    }

    // ------------------------------------------------------------ 引擎

    @PostMapping("/engines")
    public ApiResponse<CatalogAdminDtos.AdminEngineView> createEngine(
            @Valid @RequestBody CatalogAdminDtos.EngineCreateRequest body
    ) {
        return ApiResponse.ok(catalog.createEngine(requireAdmin(), body));
    }

    @PatchMapping("/engines/{id}")
    public ApiResponse<CatalogAdminDtos.AdminEngineView> updateEngine(
            @PathVariable String id,
            @Valid @RequestBody CatalogAdminDtos.EngineUpdateRequest body
    ) {
        return ApiResponse.ok(catalog.updateEngine(requireAdmin(), id, body));
    }

    /** 被会话引用时返回 409；带 {@code ?force=true} 才允许强制删除 */
    @DeleteMapping("/engines/{id}")
    public ApiResponse<AdminDtos.ActionResultView> deleteEngine(
            @PathVariable String id,
            @RequestParam(defaultValue = "false") boolean force
    ) {
        return ApiResponse.ok(catalog.deleteEngine(requireAdmin(), id, force));
    }

    // ------------------------------------------------------------ 模型

    @PostMapping("/models")
    public ApiResponse<AgentDtos.ModelView> createModel(
            @Valid @RequestBody CatalogAdminDtos.ModelCreateRequest body
    ) {
        return ApiResponse.ok(catalog.createModel(requireAdmin(), body));
    }

    @PatchMapping("/models/{id}")
    public ApiResponse<AgentDtos.ModelView> updateModel(
            @PathVariable String id,
            @Valid @RequestBody CatalogAdminDtos.ModelUpdateRequest body
    ) {
        return ApiResponse.ok(catalog.updateModel(requireAdmin(), id, body));
    }

    /** 被会话引用时返回 409；带 {@code ?force=true} 才允许强制删除 */
    @DeleteMapping("/models/{id}")
    public ApiResponse<AdminDtos.ActionResultView> deleteModel(
            @PathVariable String id,
            @RequestParam(defaultValue = "false") boolean force
    ) {
        return ApiResponse.ok(catalog.deleteModel(requireAdmin(), id, force));
    }

    /** 取当前管理员；非管理员由安全装配先拦一次，这里是第二道保险 */
    private User requireAdmin() {
        User user = authService.requireCurrent();
        if (!user.isAdmin()) {
            throw new BizException(ErrorCode.FORBIDDEN, "需要管理员权限");
        }
        return user;
    }
}
