package com.loom.web;

import com.loom.common.settings.AppSetting;
import com.loom.common.settings.SettingsService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * {@code GET /api/public/config} 的契约测试。
 *
 * <p>纯 MockMvc（standalone，不起 Spring 上下文、不连库）：这个接口没有业务逻辑，
 * 价值全在<b>契约</b>上 —— 登录页靠它决定"显示注册入口"还是"显示请联系管理员"。
 * 字段名或语义一变，前端就会悄悄把入口放出来（或者永远关着）。
 */
class PublicConfigControllerTest {

    private static MockMvc mvc(boolean registrationEnabled) {
        return MockMvcBuilders.standaloneSetup(
                new PublicConfigController(new FakeSettings(registrationEnabled))).build();
    }

    @Test
    @DisplayName("★ 注册关着（默认）：registrationEnabled=false")
    void registrationClosedByDefault() throws Exception {
        mvc(false).perform(get("/api/public/config"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andExpect(jsonPath("$.data.registrationEnabled").value(false));
    }

    @Test
    @DisplayName("★ 管理员打开开关后：同一个接口立刻变成 true（前端据此恢复注册入口）")
    void registrationOpenWhenEnabled() throws Exception {
        mvc(true).perform(get("/api/public/config"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.registrationEnabled").value(true));
    }

    /** 只回答"注册开没开"；问别的说明这个公开接口越界了 */
    private static final class FakeSettings extends SettingsService {

        private final boolean registrationEnabled;

        FakeSettings(boolean registrationEnabled) {
            super(null);
            this.registrationEnabled = registrationEnabled;
        }

        @Override
        public boolean booleanValue(AppSetting def) {
            if (def != AppSetting.REGISTRATION_ENABLED) {
                throw new AssertionError("公开配置只该问 registration.enabled，却问了 " + def.key());
            }
            return registrationEnabled;
        }
    }
}
