package com.loom.user.dto;

import com.fasterxml.jackson.annotation.JsonAlias;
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
            @Size(min = 10, max = 100, message = "密码长度需在 10-100 之间") String password,
            @JsonAlias("name")
            @NotBlank(message = "昵称不能为空") @Size(max = 40, message = "昵称最长 40 字") String nickname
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
