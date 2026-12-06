package com.loom.user.controller;

import com.loom.common.api.GlobalExceptionHandler;
import com.loom.user.UserTestApplication;
import com.loom.user.model.Role;
import com.loom.user.model.User;
import com.loom.user.repository.UserMapper;
import com.loom.user.service.AuthService;
import com.loom.user.service.UserService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.annotation.Transactional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 用户改<b>自己的</b>基本信息（{@code GET} / {@code PATCH /api/users/me}）。
 *
 * <p>真 Spring 上下文 + 真 MySQL（{@code loom_test}）+ 真 {@link UserService}，
 * 外面套一层 standalone MockMvc（不起 Web 容器、不装 Spring Security）：
 * 这里要验的是<b>HTTP 契约 + 真的落库</b>，而不是鉴权装配（那在 {@code SecurityConfig} 里，
 * 由 {@code /api/**} 的 {@code authenticated()} 统一保证）。
 *
 * <h3>这个接口的边界（就是下面这几个用例）</h3>
 * <ol>
 *   <li>能改：昵称（去首尾空格，1-40 字）；</li>
 *   <li>不能改：邮箱 / 角色 / 站点上限 / token 额度 / 封禁状态 ——
 *       请求体里<b>根本没有</b>这些字段，多传的键被 Jackson <b>静默忽略</b>
 *       （Spring Boot 关闭了 {@code FAIL_ON_UNKNOWN_PROPERTIES}，所以不是 400，是"没发生"）；</li>
 *   <li>不吊销会话：{@code session_version} 一动不动（昵称不是凭据）；</li>
 *   <li>不落审计：{@code audit_logs} 是管理员动作的账本，自己改昵称只打 INFO 日志。</li>
 * </ol>
 */
@SpringBootTest(classes = UserTestApplication.class)
@Transactional
class UserProfileTest {

    @Autowired
    private UserService userService;

    @Autowired
    private UserMapper userMapper;

    private MockMvc mvc;
    private User me;

    @BeforeEach
    void setUp() {
        me = userService.create("me@loom.local", "loom123456", "林知夏", Role.USER, 2);
        mvc = MockMvcBuilders
                .standaloneSetup(new UserController(new FakeAuth(me), userService))
                .setControllerAdvice(new GlobalExceptionHandler())
                .build();
    }

    // ------------------------------------------------------------ 读

    @Test
    @DisplayName("★ GET /api/users/me：邮箱、角色、注册时间都在（设置页的只读那块靠它）")
    void getMe() throws Exception {
        mvc.perform(get("/api/users/me"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andExpect(jsonPath("$.data.id").value(me.getId()))
                .andExpect(jsonPath("$.data.email").value("me@loom.local"))
                .andExpect(jsonPath("$.data.nickname").value("林知夏"))
                .andExpect(jsonPath("$.data.role").value("USER"))
                .andExpect(jsonPath("$.data.siteLimit").value(2))
                .andExpect(jsonPath("$.data.suspended").value(false))
                // 注册时间：ISO-8601（UTC），不是时间戳数字
                .andExpect(jsonPath("$.data.createdAt").value(me.getCreatedAt().toString()));
    }

    // ------------------------------------------------------------ 改昵称

    @Test
    @DisplayName("★ 改昵称：去首尾空格、同步首字母、返回体里是新昵称、真的落库")
    void updateNickname() throws Exception {
        mvc.perform(patch("/api/users/me")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"nickname\":\"  阿萝  \"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.nickname").value("阿萝"))
                .andExpect(jsonPath("$.data.initial").value("阿"));

        User stored = userMapper.selectById(me.getId());
        assertThat(stored.getNickname()).isEqualTo("阿萝");
        assertThat(stored.getInitial()).isEqualTo("阿");
        // 昵称不是凭据：改它不该把其他设备上的会话踢掉
        assertThat(stored.getSessionVersion()).isZero();
    }

    @Test
    @DisplayName("★ 空白昵称 → 400，库里一个字节都没动")
    void blankNicknameIsRejected() throws Exception {
        mvc.perform(patch("/api/users/me")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"nickname\":\"   \"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value(10001));

        assertThat(userMapper.selectById(me.getId()).getNickname()).isEqualTo("林知夏");
    }

    @Test
    @DisplayName("★ 超长昵称（41 字）→ 400；40 字是合法的边界")
    void nicknameLengthBoundary() throws Exception {
        mvc.perform(patch("/api/users/me")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"nickname\":\"" + "阿".repeat(41) + "\"}"))
                .andExpect(status().isBadRequest());

        String forty = "阿".repeat(40);
        mvc.perform(patch("/api/users/me")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"nickname\":\"" + forty + "\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.nickname").value(forty));

        assertThat(userMapper.selectById(me.getId()).getNickname()).isEqualTo(forty);
    }

    // ------------------------------------------------------------ 越权字段

    @Test
    @DisplayName("★ 试着改 email / role / 站点上限 / 额度 / 封禁：静默忽略，一个都没变")
    void privilegedFieldsAreIgnored() throws Exception {
        mvc.perform(patch("/api/users/me")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"nickname":"阿萝",
                                 "email":"hacker@evil.local",
                                 "role":"ADMIN",
                                 "siteLimit":999,
                                 "quotaLimit":99000000,
                                 "suspended":true,
                                 "sessionVersion":99,
                                 "createdAt":"2020-01-01T00:00:00Z"}
                                """))
                // 不是 400：多传的键被忽略（契约是"只有 nickname 会被采纳"）
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.nickname").value("阿萝"))
                .andExpect(jsonPath("$.data.email").value("me@loom.local"))
                .andExpect(jsonPath("$.data.role").value("USER"))
                .andExpect(jsonPath("$.data.siteLimit").value(2));

        User stored = userMapper.selectById(me.getId());
        assertThat(stored.getNickname()).isEqualTo("阿萝");      // 只有这个变了
        assertThat(stored.getEmail()).isEqualTo("me@loom.local");
        assertThat(stored.getRole()).isEqualTo(Role.USER);
        assertThat(stored.getSiteLimit()).isEqualTo(2);
        assertThat(stored.getQuotaLimit()).isNull();
        assertThat(stored.isSuspended()).isFalse();
        assertThat(stored.getSessionVersion()).isZero();
        assertThat(stored.getCreatedAt()).isEqualTo(me.getCreatedAt());
    }

    // ------------------------------------------------------------ 装配

    /** 只回答"当前用户是谁" */
    private static final class FakeAuth extends AuthService {
        private final User user;

        FakeAuth(User user) {
            super(null, null, null, null);
            this.user = user;
        }

        @Override
        public User requireCurrent() {
            return user;
        }
    }
}
