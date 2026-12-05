package com.loom.user.controller;

import com.loom.common.api.ApiResponse;
import com.loom.common.api.ErrorCode;
import com.loom.user.dto.UserDtos;
import com.loom.user.service.AuthService;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.validation.Valid;
import org.springframework.http.ResponseEntity;
import org.springframework.security.web.csrf.CsrfToken;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/**
 * 认证入口。这一组路径在安全装配里被设为匿名可访问，且豁免 CSRF
 * （登录前还拿不到 token）。
 */
@RestController
@RequestMapping("/api/auth")
public class AuthController {

    private final AuthService authService;

    public AuthController(AuthService authService) {
        this.authService = authService;
    }

    /** 前端在首个写请求前调用，拿到 CSRF token 后放进 X-XSRF-TOKEN */
    @GetMapping("/csrf")
    public ApiResponse<Map<String, String>> csrf(CsrfToken token) {
        return ApiResponse.ok(Map.of("token", token.getToken()));
    }

    /** 当前用户；未登录返回 401（前端据此判断是否需要跳登录页） */
    @GetMapping("/me")
    public ResponseEntity<ApiResponse<UserDtos.UserView>> me() {
        return authService.current()
                .map(user -> ResponseEntity.ok(ApiResponse.ok(
                        new UserDtos.UserView(user.getId(), user.getEmail(), user.getNickname(),
                                user.getUsername(), user.getInitial(), user.getRole().name(),
                                user.getSiteLimit(), user.isSuspended()))))
                .orElseGet(() -> ResponseEntity.status(ErrorCode.UNAUTHORIZED.status())
                        .body(ApiResponse.fail(ErrorCode.UNAUTHORIZED, "未登录")));
    }

    @PostMapping("/register")
    public ApiResponse<UserDtos.AuthResponse> register(
            @Valid @RequestBody UserDtos.RegisterRequest body,
            HttpServletRequest request,
            HttpServletResponse response
    ) {
        return ApiResponse.ok(new UserDtos.AuthResponse(
                authService.register(body, request, response)));
    }

    @PostMapping("/login")
    public ApiResponse<UserDtos.AuthResponse> login(
            @Valid @RequestBody UserDtos.LoginRequest body,
            HttpServletRequest request,
            HttpServletResponse response
    ) {
        return ApiResponse.ok(new UserDtos.AuthResponse(
                authService.login(body, request, response)));
    }

    @PostMapping("/logout")
    public ApiResponse<Map<String, Boolean>> logout(
            HttpServletRequest request, HttpServletResponse response
    ) {
        authService.logout(request, response);
        return ApiResponse.ok(Map.of("ok", true));
    }

    /**
     * 签发一次性登录链接。本项目不发邮件，直接把链接返回给前端。
     */
    @PostMapping("/magic-link")
    public ApiResponse<UserDtos.MagicLinkResponse> magicLink(
            @Valid @RequestBody UserDtos.MagicLinkRequest body
    ) {
        return ApiResponse.ok(new UserDtos.MagicLinkResponse(
                true, authService.issueMagicLink(body.email())));
    }

    /**
     * 消费一次性登录链接。
     */
    @PostMapping("/magic-link/consume")
    public ApiResponse<UserDtos.AuthResponse> consumeMagicLink(
            @Valid @RequestBody UserDtos.MagicLinkConsumeRequest body,
            HttpServletRequest request,
            HttpServletResponse response
    ) {
        return ApiResponse.ok(new UserDtos.AuthResponse(
                authService.consumeMagicLink(body.token(), request, response)));
    }
}
