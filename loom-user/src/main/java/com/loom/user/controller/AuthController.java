package com.loom.user.controller;

import com.loom.common.api.ApiResponse;
import com.loom.common.api.ErrorCode;
import com.loom.user.dto.UserDtos;
import com.loom.user.service.AuthService;
import com.loom.user.service.UserService;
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
 * 认证入口。
 *
 * <p>这一组里<b>只有登录前的几项</b>（注册 / 登录 / 魔法链接 / 登出）在安全装配里
 * 匿名可访问并豁免 CSRF —— 登录前还拿不到 token。
 *
 * <p>{@code POST /password} 是例外：它改的是<b>已登录账号</b>的凭据，所以在
 * {@code SecurityConfig} 里单独标了 {@code authenticated()}，也<b>没有</b>进
 * CSRF 豁免名单（改动会话状态的接口不该能被第三方站点借道触发）。
 */
@RestController
@RequestMapping("/api/auth")
public class AuthController {

    private final AuthService authService;
    private final UserService userService;

    public AuthController(AuthService authService, UserService userService) {
        this.authService = authService;
        this.userService = userService;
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
                // 投影只在 UserService#toView 里有一份：以前这里手抄了一遍 record 构造，
                // 加一个字段（例如 createdAt）就要记得改两处，漏掉的那一处会静默少一个字段
                .map(user -> ResponseEntity.ok(ApiResponse.ok(userService.toView(user))))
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
     * 修改<b>自己</b>的密码：{@code { currentPassword, newPassword }} → {@code {"ok": true}}。
     *
     * <p>要登录态，且要带上正确的<b>当前密码</b>：
     * <ul>
     *   <li>当前密码不对 → 400 {@link ErrorCode#CURRENT_PASSWORD_WRONG}
     *       （不是 401 —— 401 在本项目里表示"没登录"，前端会据此跳登录页）；</li>
     *   <li>新密码长度不在 10-100 / 与当前密码相同 → 400；</li>
     *   <li>成功 → 200 {@code {"ok": true}}，<b>其他会话立刻失效、当前会话保留</b>
     *       （做法见 {@link AuthService#changePassword}）。</li>
     * </ul>
     * 响应里不回显任何密码，也不回显用户资料：前端改完这一页还能用，不需要新数据。
     *
     * @throws com.loom.common.api.BizException 当前密码不对（400）/ 未登录（401）/ 新旧相同（400）
     */
    @PostMapping("/password")
    public ApiResponse<Map<String, Boolean>> changePassword(
            @Valid @RequestBody UserDtos.ChangePasswordRequest body,
            HttpServletRequest request
    ) {
        authService.changePassword(body, request);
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
