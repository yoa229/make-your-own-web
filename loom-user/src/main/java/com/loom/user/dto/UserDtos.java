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

    /**
     * 用户改<b>自己</b>的基本信息（{@code PATCH /api/users/me}）。
     *
     * <h3>★ 这里刻意只有昵称一个字段</h3>
     * 邮箱 / 角色 / 站点上限 / token 额度 / 封禁状态都是<b>管理员权限</b>，
     * 由各自的接口维护（{@code PATCH /api/admin/users/{id}} 等）。这个请求体里
     * <b>没有</b>它们的字段，所以"用户给自己加管理员"在类型层面就不可能 ——
     * 不是靠某一行校验挡住的。
     *
     * <p>请求体里多出来的键（例如 {@code {"nickname":"阿萝","role":"ADMIN"}}）走 Jackson
     * 的默认策略：<b>静默忽略</b>（Spring Boot 关闭了
     * {@code FAIL_ON_UNKNOWN_PROPERTIES}）。也就是说这个接口<b>不会因为</b>
     * 多传一个 {@code role} 就 400 —— 它只是不被采纳。要改那些字段请用管理端接口。
     *
     * @param nickname 昵称 / 显示名：1-40 字，服务层会去掉首尾空格并拒绝全空白
     *                 （{@code name} 作为旧字段名继续被接受，见 {@link JsonAlias}）
     */
    public record UpdateProfileRequest(
            @JsonAlias("name")
            @NotBlank(message = "昵称不能为空")
            @Size(max = UserService.MAX_NICKNAME_LENGTH, message = "昵称最长 40 字") String nickname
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
     * @param createdAt 注册时间（UTC 的 ISO-8601）；设置页的「个人资料」用它显示"什么时候来的"。
     *                  老响应里没有这个字段时前端显示「—」，不编一个时间出来
     */
    public record UserView(
            String id,
            String email,
            String nickname,
            String username,
            String initial,
            String role,
            int siteLimit,
            boolean suspended,
            String createdAt
    ) {
    }

    public record AuthResponse(UserView user) {
    }
}
