package com.loom.user.controller;

import com.loom.common.api.ApiResponse;
import com.loom.user.dto.UserDtos;
import com.loom.user.model.User;
import com.loom.user.service.AuthService;
import com.loom.user.service.UserService;
import jakarta.validation.Valid;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 当前用户的资料（{@code GET} / {@code PATCH /api/users/me}）。所有接口都要求已登录。
 *
 * <h3>★ 这里只改「自己的基本信息」，也就是一个昵称</h3>
 * 邮箱 / 角色 / 站点上限 / token 额度 / 封禁状态都属于<b>管理员权限</b>：
 * <ul>
 *   <li>请求体（{@link UserDtos.UpdateProfileRequest}）里压根没有这些字段，
 *       所以"用户把自己改成管理员"在类型层面就不可能；</li>
 *   <li>请求体里多传的键（例如 {@code role} / {@code email} / {@code quotaLimit}）
 *       会被 Jackson <b>静默忽略</b>（Spring Boot 关掉了 FAIL_ON_UNKNOWN_PROPERTIES），
 *       既不改任何东西、也不给 400 —— 这个契约在
 *       {@code UserProfileTest} 里用真实库锁住。</li>
 * </ul>
 *
 * <p>改昵称<b>不吊销会话</b>：昵称不是凭据，改它不影响任何鉴权判断，
 * 所以不像改密码那样递增 {@code session_version}。也不落 {@code audit_logs}
 * （那是管理员动作的账本），按本模块惯例打一条 INFO 日志。
 */
@RestController
@RequestMapping("/api/users/me")
public class UserController {

    private final AuthService authService;
    private final UserService userService;

    public UserController(AuthService authService, UserService userService) {
        this.authService = authService;
        this.userService = userService;
    }

    @GetMapping
    public ApiResponse<UserDtos.UserView> me() {
        User user = authService.requireCurrent();
        return ApiResponse.ok(userService.toView(user));
    }

    @PatchMapping
    public ApiResponse<UserDtos.UserView> updateProfile(
            @Valid @RequestBody UserDtos.UpdateProfileRequest body
    ) {
        User user = authService.requireCurrent();
        return ApiResponse.ok(userService.toView(
                userService.updateProfile(user.getId(), body.nickname())));
    }
}
