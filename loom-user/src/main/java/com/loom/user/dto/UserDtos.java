package com.loom.user.dto;

import com.fasterxml.jackson.annotation.JsonAlias;
import com.loom.user.service.UserService;
import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

/** 用户模块的请求 / 响应载体。 */
public final class UserDtos {

    private UserDtos() {
    }

    // ------------------------------------------------------------ 请求

    /**
     * @param nickname 昵称 / 显示名（{@code users.nickname}）。
     *                 {@code name} 作为旧字段名继续被接受（{@link JsonAlias}），
     *                 只是不再出现在契约文档里。
     */
    public record RegisterRequest(
            @Email(message = "邮箱格式不正确") @NotBlank(message = "邮箱不能为空") String email,
            @NotBlank(message = "密码不能为空")
            @Size(min = UserService.MIN_PASSWORD_LENGTH, max = UserService.MAX_PASSWORD_LENGTH,
                    message = "密码长度需在 10-100 之间") String password,
            @JsonAlias("name")
            @NotBlank(message = "昵称不能为空") @Size(max = 40, message = "昵称最长 40 字") String nickname
    ) {
    }

    /**
     * 修改自己的密码（{@code POST /api/auth/password}）。
     *
     * <p>为什么<b>要填当前密码</b>：会话不足以证明"是本人要改密码" ——
     * 一台没锁屏的浏览器、一个被顺手借走的标签页都能带上会话。
     * 要求当前密码，就把"改密码"重新绑回"知道旧密码的人"。
     *
     * <p>长度规则与注册 / 管理员建用户<b>完全同一套</b>（直接引用
     * {@link UserService#MIN_PASSWORD_LENGTH} / {@link UserService#MAX_PASSWORD_LENGTH}），
     * 不在这里另写一份 10 和 100。
     *
     * @param newPassword 新密码；与当前密码相同时由 {@code AuthService} 拒绝（400）
     */
    public record ChangePasswordRequest(
            @NotBlank(message = "当前密码不能为空") String currentPassword,
            @NotBlank(message = "新密码不能为空")
            @Size(min = UserService.MIN_PASSWORD_LENGTH, max = UserService.MAX_PASSWORD_LENGTH,
                    message = "密码长度需在 10-100 之间") String newPassword
    ) {
    }

    public record LoginRequest(
            @Email(message = "邮箱格式不正确") @NotBlank(message = "邮箱不能为空") String email,
            @NotBlank(message = "密码不能为空") String password
    ) {
    }

    public record UpdateProfileRequest(
            @JsonAlias("name")
            @NotBlank(message = "昵称不能为空") @Size(max = 40, message = "昵称最长 40 字") String nickname
    ) {
    }

    public record MagicLinkRequest(
            @Email(message = "邮箱格式不正确") @NotBlank(message = "邮箱不能为空") String email
    ) {
    }

    public record MagicLinkConsumeRequest(
            @NotBlank(message = "链接无效") String token
    ) {
    }

    /** {@code devLink} 仅开发环境返回：本项目不发邮件，直接把一次性链接交给前端 */
    public record MagicLinkResponse(boolean sent, String devLink) {
    }

    // ------------------------------------------------------------ 响应

    /**
     * 当前用户的对外投影。
     *
     * @param nickname 昵称 / 显示名（可改）
     * @param username 账号标识，<b>可空、不是唯一键</b>，仅供展示（例如卡片署名）；
     *                 登录永远只认 {@code email}
     */
    public record UserView(
            String id,
            String email,
            String nickname,
            String username,
            String initial,
            String role,
            int siteLimit,
            boolean suspended
    ) {
    }

    public record AuthResponse(UserView user) {
    }
}
