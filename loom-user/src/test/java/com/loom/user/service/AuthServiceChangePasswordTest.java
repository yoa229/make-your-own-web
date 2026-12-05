package com.loom.user.service;

import com.loom.common.api.BizException;
import com.loom.common.api.ErrorCode;
import com.loom.user.dto.UserDtos;
import com.loom.user.model.Role;
import com.loom.user.model.User;
import com.loom.user.security.SessionVersionFilter;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpSession;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;

import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * "改自己的密码"（{@code POST /api/auth/password}）的行为测试。
 *
 * <p>不起 Spring 上下文、不连库：这里要盯的是三段<b>顺序与取舍</b>，
 * 而它们都不是"存进去了没有"这一类可以靠查库回答的问题：
 * <ol>
 *   <li><b>当前密码不对必须立刻拒绝</b>，而且一个新密码都不许写 ——
 *       不验旧密码就等于"任何拿到会话的人都能改密码"；</li>
 *   <li><b>新旧相同必须拒绝</b> —— 否则用户以为改了，旧密码其实照样能用；</li>
 *   <li><b>踢别人但不踢自己</b> —— 递增 {@code sessionVersion} 让其他会话失效，
 *       但必须把<b>新的</b>版本号写回当前 session，否则用户改完密码
 *       连自己都被踢回登录页。</li>
 * </ol>
 * 第 3 条是这个功能最容易写错的地方：漏掉那一行 {@code setAttribute}，
 * 功能"看起来"完全正常（200、新密码能登录），只有当前用户发现自己的页面
 * 突然全 401 了 —— 所以要用一个可断言的事实把它钉住。
 */
class AuthServiceChangePasswordTest {

    private static final String EMAIL = "lin@loom.local";
    private static final String OLD_PASSWORD = "loom1234-old";
    private static final String NEW_PASSWORD = "loom1234-new";

    private UserService users;
    private User user;
    private AuthService auth;

    @BeforeEach
    void setUp() {
        users = mock(UserService.class);
        user = new User();
        user.setId("u_lin");
        user.setEmail(EMAIL);
        user.setNickname("林知夏");
        user.setRole(Role.ADMIN);
        user.setPasswordHash("$2a$04$hash");
        user.setSessionVersion(3);

        when(users.byEmail(EMAIL)).thenReturn(Optional.of(user));

        // 已经登录：SecurityContextHolder 里放着这个邮箱的认证（requireCurrent 靠它）
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(EMAIL, null, List.of()));

        auth = new AuthService(users, null, null, null);
    }

    @AfterEach
    void clearSecurityContext() {
        SecurityContextHolder.clearContext();
    }

    @Test
    @DisplayName("★ 当前密码不对：抛 CURRENT_PASSWORD_WRONG（400），一个字节都不写库")
    void wrongCurrentPasswordIsRejected() {
        when(users.passwordMatches(user, "猜的")).thenReturn(false);

        assertThatThrownBy(() -> auth.changePassword(
                new UserDtos.ChangePasswordRequest("猜的", NEW_PASSWORD), mock(HttpServletRequest.class)))
                .isInstanceOf(BizException.class)
                .hasMessage("当前密码不正确")
                .extracting(e -> ((BizException) e).errorCode())
                .isEqualTo(ErrorCode.CURRENT_PASSWORD_WRONG);

        // 关键：密码没被改、会话版本没动
        verify(users, never()).setPassword(any(), any());
    }

    @Test
    @DisplayName("★ 新密码与当前密码相同：400，并说明原因（否则用户以为改了、其实没改）")
    void sameNewPasswordIsRejected() {
        when(users.passwordMatches(user, OLD_PASSWORD)).thenReturn(true);

        assertThatThrownBy(() -> auth.changePassword(
                new UserDtos.ChangePasswordRequest(OLD_PASSWORD, OLD_PASSWORD),
                mock(HttpServletRequest.class)))
                .isInstanceOf(BizException.class)
                .hasMessage("新密码不能与当前密码相同")
                .extracting(e -> ((BizException) e).errorCode())
                .isEqualTo(ErrorCode.PARAM_INVALID);

        verify(users, never()).setPassword(any(), any());
    }

    @Test
    @DisplayName("★ 改成功：写新密码，并把新版本号写回当前会话 —— 踢别人，不踢自己")
    void successBumpsVersionIntoCurrentSessionOnly() {
        when(users.passwordMatches(user, OLD_PASSWORD)).thenReturn(true);
        when(users.passwordMatches(user, NEW_PASSWORD)).thenReturn(false);
        User updated = new User();
        updated.setId(user.getId());
        updated.setEmail(EMAIL);
        updated.setSessionVersion(4);          // setPassword 内部 +1
        when(users.setPassword(user.getId(), NEW_PASSWORD)).thenReturn(updated);

        HttpSession session = mock(HttpSession.class);
        HttpServletRequest http = mock(HttpServletRequest.class);
        when(http.getSession(true)).thenReturn(session);

        auth.changePassword(new UserDtos.ChangePasswordRequest(OLD_PASSWORD, NEW_PASSWORD), http);

        verify(users).setPassword("u_lin", NEW_PASSWORD);
        // 就是这一行决定"自己不会被自己的改密码踢下线"：
        // 当前 session 里存的版本号从 3 变成 4，下一个请求与库里的 4 比对通过；
        // 其他会话里仍是 3，它们的下一个请求会被 SessionVersionFilter 判 401。
        verify(session).setAttribute(SessionVersionFilter.SESSION_VERSION_ATTR, 4);
    }

    @Test
    @DisplayName("未登录：抛 UNAUTHORIZED，什么也不改")
    void anonymousCannotChangePassword() {
        SecurityContextHolder.clearContext();

        assertThatThrownBy(() -> auth.changePassword(
                new UserDtos.ChangePasswordRequest(OLD_PASSWORD, NEW_PASSWORD),
                mock(HttpServletRequest.class)))
                .isInstanceOf(BizException.class)
                .extracting(e -> ((BizException) e).errorCode())
                .isEqualTo(ErrorCode.UNAUTHORIZED);

        verify(users, never()).setPassword(any(), any());
    }
}
