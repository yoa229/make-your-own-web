package com.loom.user.service;

import com.loom.common.api.BizException;
import com.loom.common.api.ErrorCode;
import com.loom.common.settings.AppSetting;
import com.loom.common.settings.SettingsService;
import com.loom.user.dto.UserDtos;
import com.loom.user.model.Role;
import com.loom.user.model.User;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.security.web.context.SecurityContextRepository;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 自助注册开关（{@code registration.enabled}）的行为测试。
 *
 * <p>不起 Spring 上下文、不连库：这里要盯的只有一件事 ——
 * <b>开关是关着的时候，{@code register} 必须在建用户之前就拒绝</b>。
 * 用假的 {@link SettingsService}（只回答开关与默认站点上限）+ Mockito 的
 * {@link UserService}，就能把"到底有没有走到建用户"变成可断言的事实。
 *
 * <p>为什么这条值得单独测：自助注册被关掉是<b>安全默认值</b>。
 * 一旦有人把开关判断挪到建用户之后（或删掉），平台就恢复到"谁都能注册、
 * 谁都能拿到一个能起 harness 的账号"，而这种回归不会报错、只会安静地放开入口。
 */
class AuthServiceRegisterTest {

    private static final UserDtos.RegisterRequest REQUEST =
            new UserDtos.RegisterRequest("new@loom.local", "loom123456", "新来的");

    @Test
    @DisplayName("★ 关闭时拒绝注册：抛 REGISTRATION_CLOSED，消息写清'找管理员'，绝不建用户")
    void registerRejectedWhenClosed() {
        UserService users = mock(UserService.class);
        AuthService auth = new AuthService(users, null, null, new FakeSettings(false));

        assertThatThrownBy(() -> auth.register(REQUEST, null, null))
                .isInstanceOf(BizException.class)
                .hasMessage("自助注册已关闭（管理员可以在平台设置里打开）。需要账号请联系管理员创建。")
                .extracting(e -> ((BizException) e).errorCode())
                .isEqualTo(ErrorCode.REGISTRATION_CLOSED);

        // 关键：一个用户都没建、也没有任何登录态写入
        verify(users, never()).create(any(), any(), any(), any(), anyInt());
    }

    @Test
    @DisplayName("打开时照常注册：站点上限取设置项 default-site-limit，身份是普通用户")
    void registerSucceedsWhenEnabled() {
        UserService users = mock(UserService.class);
        User created = new User();
        created.setId("u_new");
        created.setEmail("new@loom.local");
        created.setNickname("新来的");
        created.setRole(Role.USER);
        created.setSiteLimit(2);
        UserDtos.UserView view = new UserDtos.UserView("u_new", "new@loom.local", "新来的",
                "new", "新", Role.USER.name(), 2, false, "2026-01-01T00:00:00Z");
        when(users.create("new@loom.local", "loom123456", "新来的", Role.USER, 2)).thenReturn(created);
        when(users.toView(created)).thenReturn(view);
        when(users.byEmail("new@loom.local")).thenReturn(java.util.Optional.empty());

        HttpServletRequest http = mock(HttpServletRequest.class);
        HttpServletResponse response = mock(HttpServletResponse.class);
        SecurityContextRepository contextRepository = mock(SecurityContextRepository.class);

        AuthService auth = new AuthService(users, null, contextRepository, new FakeSettings(true));

        UserDtos.UserView result = auth.register(REQUEST, http, response);

        assertThat(result).isSameAs(view);
        verify(users).create("new@loom.local", "loom123456", "新来的", Role.USER, 2);
        // 登录态显式落库（Security 用了 requireExplicitSave）
        verify(contextRepository).saveContext(any(), any(), any());
    }

    /** 只回答注册开关与默认站点上限；问别的说明代码跑偏了，直接炸掉 */
    private static final class FakeSettings extends SettingsService {

        private final boolean registrationEnabled;

        FakeSettings(boolean registrationEnabled) {
            super(null);
            this.registrationEnabled = registrationEnabled;
        }

        @Override
        public boolean booleanValue(AppSetting def) {
            if (def != AppSetting.REGISTRATION_ENABLED) {
                throw new AssertionError("注册流程只该问 registration.enabled，却问了 " + def.key());
            }
            return registrationEnabled;
        }

        @Override
        public int intValue(AppSetting def) {
            if (def != AppSetting.DEFAULT_SITE_LIMIT) {
                throw new AssertionError("注册流程只该问 default-site-limit，却问了 " + def.key());
            }
            return 2;
        }
    }
}
