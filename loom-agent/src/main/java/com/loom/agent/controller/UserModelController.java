package com.loom.agent.controller;

import com.loom.agent.dto.AgentDtos;
import com.loom.agent.dto.UserModelDtos;
import com.loom.agent.service.UserModelService;
import com.loom.common.api.ApiResponse;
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

import java.util.List;
import java.util.Map;

/**
 * 「我的模型」—— 用户自建的模型。
 *
 * <p>一个模型条目就是一份自包含的配置：名字 + 协议 + base_url + Key + 属性。
 * 用户模型与平台模型落在同一张 {@code models} 表，只是 {@code owner_id = 当前用户}，
 * 所以它既能出现在 {@code GET /api/models} 的返回里，
 * 也能直接被会话选中运行。
 *
 * <p><b>Key 只进不出</b>：请求里有 {@code apiKey}，响应里只有 {@code hasApiKey}。
 */
@RestController
@RequestMapping("/api/users/me/models")
public class UserModelController {

    private final AuthService authService;
    private final UserModelService models;

    public UserModelController(AuthService authService, UserModelService models) {
        this.authService = authService;
        this.models = models;
    }

    @GetMapping
    public ApiResponse<List<AgentDtos.ModelView>> list() {
        User user = authService.requireCurrent();
        return ApiResponse.ok(models.list(user.getId()));
    }

    @PostMapping
    public ApiResponse<AgentDtos.ModelView> create(
            @Valid @RequestBody UserModelDtos.CreateModelRequest body
    ) {
        User user = authService.requireCurrent();
        return ApiResponse.ok(models.create(user.getId(), body));
    }

    /** {@code apiKey} 不传或传空串表示不改，传新值表示替换 */
    @PatchMapping("/{id}")
    public ApiResponse<AgentDtos.ModelView> update(
            @PathVariable String id,
            @Valid @RequestBody UserModelDtos.UpdateModelRequest body
    ) {
        User user = authService.requireCurrent();
        return ApiResponse.ok(models.update(user.getId(), id, body));
    }

    /** 被会话引用时返回 409；带 {@code ?force=true} 才允许强制删除 */
    @DeleteMapping("/{id}")
    public ApiResponse<Map<String, Boolean>> delete(
            @PathVariable String id,
            @RequestParam(defaultValue = "false") boolean force
    ) {
        User user = authService.requireCurrent();
        models.delete(user.getId(), id, force);
        return ApiResponse.ok(Map.of("ok", true));
    }
}
