package com.loom.admin.controller;

import com.loom.admin.dto.AdminDtos;
import com.loom.admin.service.AdminService;
import com.loom.agent.model.ToolEvent;
import com.loom.common.api.GlobalExceptionHandler;
import com.loom.user.model.Role;
import com.loom.user.model.User;
import com.loom.user.service.AuthService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 管理员「管理某个用户」的 HTTP 契约：
 * <ul>
 *   <li>{@code PATCH /api/admin/users/{id}} —— 改站点上限 / 昵称 / token 额度（额度是三态：
 *       不传 = 不改、{@code null} = 恢复全局默认、数字 = 设成它）；</li>
 *   <li>{@code POST  /api/admin/users/{id}/quota/grant} —— 在当前有效额度上加 N；</li>
 *   <li>{@code GET  /api/admin/users/{id}/sites} —— 他名下的站点（含软删除）；</li>
 *   <li>{@code GET  /api/admin/users/{id}/sessions} —— 他的会话列表；</li>
 *   <li>{@code GET  /api/admin/sessions/{id}/messages} —— 一个会话的对话内容。</li>
 * </ul>
 *
 * <p>纯 MockMvc（不起 Spring 上下文、不连库），但挂真实
 * {@link GlobalExceptionHandler}：错误码 ↔ HTTP 状态 ↔ 消息信封与生产一致。
 * 真实库上的过滤口径（只返回该用户的、含软删除、seq 升序）在 {@code AdminUserDetailTest}，
 * 额度的真实落库与审计在 {@code AdminQuotaTest}。
 *
 * <p><b>普通用户必须 403</b>：生产还有一道 URL 级 {@code hasRole("ADMIN")}
 * （{@code SecurityConfig} 的 {@code /api/admin/**}），这里验的是第二道保险
 * ——改成 {@code hasRole("USER")} 之类也不会把别人的对话放出去，
 * 更不会让普通用户给自己加额度。
 */
class AdminUserControllerTest {

    // ------------------------------------------------------------ 权限

    @Test
    @DisplayName("★ 普通用户调这四个接口一律 403（不是 404，也不是 200）")
    void ordinaryUserIsForbidden() throws Exception {
        MockMvc mvc = mvc(normalUser());

        mvc.perform(patch("/api/admin/users/u_2")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"siteLimit\":5}"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value(10004));
        mvc.perform(get("/api/admin/users/u_2/sites"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value(10004));
        mvc.perform(get("/api/admin/users/u_2/sessions"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value(10004));
        // 别人的对话内容：普通用户拿到的是 403，不是内容本身
        mvc.perform(get("/api/admin/sessions/ses_1/messages"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value(10004));
    }

    // ------------------------------------------------------------ PATCH /users/{id}

    @Test
    @DisplayName("★ 改上限：200 + 改完之后的 AdminUserView（含 siteLimit 与最新的已用数）")
    void updateUserReturnsView() throws Exception {
        RecordingAdmin admin = new RecordingAdmin();

        mvc(admin(), admin).perform(patch("/api/admin/users/u_2")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"siteLimit\":5}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andExpect(jsonPath("$.data.id").value("u_2"))
                .andExpect(jsonPath("$.data.email").value("member@loom.local"))
                .andExpect(jsonPath("$.data.siteLimit").value(5))
                .andExpect(jsonPath("$.data.siteCount").value(2))
                .andExpect(jsonPath("$.data.sessionCount").value(1))
                // 额度随用户视图一起下发：前端不必为了一行数字再请求一次
                .andExpect(jsonPath("$.data.quotaLimit").value(2_000_000))
                .andExpect(jsonPath("$.data.effectiveQuotaLimit").value(2_000_000));

        assertThat(admin.updates).containsExactly("u_2:5:null:absent");
    }

    @Test
    @DisplayName("改昵称：只传 nickname 也能改（另一个字段保持不动）")
    void updateNicknameOnly() throws Exception {
        RecordingAdmin admin = new RecordingAdmin();

        mvc(admin(), admin).perform(patch("/api/admin/users/u_2")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"nickname\":\"阿萝\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.nickname").value("阿萝"));

        assertThat(admin.updates).containsExactly("u_2:null:阿萝:absent");
    }

    // ------------------------------------------------------------ PATCH 的额度三态

    @Test
    @DisplayName("★ 额度三态①：传数字 = 设成它；②传 null = 恢复全局默认；③不传 = 不改")
    void quotaLimitTriState() throws Exception {
        RecordingAdmin admin = new RecordingAdmin();
        MockMvc mvc = mvc(admin(), admin);

        mvc.perform(patch("/api/admin/users/u_2")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"quotaLimit\":2000000}"))
                .andExpect(status().isOk());
        // 显式 null：这是"恢复跟随全局默认"，不是"没传"
        mvc.perform(patch("/api/admin/users/u_2")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"quotaLimit\":null}"))
                .andExpect(status().isOk());

        // "没传"和"传了 null"被区分成了两种意图 —— 这是 JsonNode 而不是 Long 的唯一理由
        assertThat(admin.updates).containsExactly(
                "u_2:null:null:2000000",
                "u_2:null:null:null");
    }

    @Test
    @DisplayName("额度不是整数 → 400（不会被悄悄截断成 1）")
    void quotaLimitMustBeIntegral() throws Exception {
        RecordingAdmin admin = new RecordingAdmin();

        mvc(admin(), admin).perform(patch("/api/admin/users/u_2")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"quotaLimit\":1.5}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value(10001))
                .andExpect(jsonPath("$.message").value("token 额度必须是整数"));

        assertThat(admin.updates).isEmpty();
    }

    // ------------------------------------------------------------ POST /users/{id}/quota/grant

    @Test
    @DisplayName("★ 加额度：200 + 新额度，reason 原样交给服务层（可省略）")
    void grantQuota() throws Exception {
        RecordingAdmin admin = new RecordingAdmin();
        MockMvc mvc = mvc(admin(), admin);

        mvc.perform(post("/api/admin/users/u_2/quota/grant")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"tokens\":500000,\"reason\":\"活动补偿\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andExpect(jsonPath("$.data.quotaLimit").value(2_000_000))
                .andExpect(jsonPath("$.data.effectiveQuotaLimit").value(2_000_000));

        // reason 是可选的：只传 tokens 一样能加
        mvc.perform(post("/api/admin/users/u_2/quota/grant")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"tokens\":100000}"))
                .andExpect(status().isOk());

        assertThat(admin.grants).containsExactly(
                "u_2:500000:活动补偿",
                "u_2:100000:null");
    }

    @Test
    @DisplayName("★ 加额度：tokens 缺省 / 0 / 负数 / 超过 1 亿 → 400，且不会走到服务层")
    void grantQuotaRejectsInvalidTokens() throws Exception {
        RecordingAdmin admin = new RecordingAdmin();
        MockMvc mvc = mvc(admin(), admin);

        mvc.perform(post("/api/admin/users/u_2/quota/grant")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"reason\":\"忘了填数字\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value(10001));

        for (String body : List.of("{\"tokens\":0}", "{\"tokens\":-1}",
                "{\"tokens\":100000001}")) {
            mvc.perform(post("/api/admin/users/u_2/quota/grant")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(body))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.code").value(10001));
        }

        assertThat(admin.grants).isEmpty();
    }

    @Test
    @DisplayName("★ 加额度：普通用户 403（不是 404、也不是 200）")
    void grantQuotaForbiddenForOrdinaryUser() throws Exception {
        MockMvc mvc = mvc(normalUser());

        mvc.perform(post("/api/admin/users/u_2/quota/grant")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"tokens\":500000}"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value(10004));
    }

    @Test
    @DisplayName("★ 上限越界（-1 / 1001）是 400，且根本不会走到服务层")
    void updateSiteLimitOutOfRangeIsBadRequest() throws Exception {
        RecordingAdmin admin = new RecordingAdmin();
        MockMvc mvc = mvc(admin(), admin);

        mvc.perform(patch("/api/admin/users/u_2")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"siteLimit\":1001}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value(10001))
                .andExpect(jsonPath("$.message").value("siteLimit 站点上限最大 1000"));

        mvc.perform(patch("/api/admin/users/u_2")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"siteLimit\":-1}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value(10001));

        // 昵称超长同样是 400（与建用户同一套 40 字规则）
        mvc.perform(patch("/api/admin/users/u_2")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"nickname\":\"" + "阿".repeat(41) + "\"}"))
                .andExpect(status().isBadRequest());

        assertThat(admin.updates).isEmpty();
    }

    // ------------------------------------------------------------ GET /users/{id}/sites

    @Test
    @DisplayName("★ 站点列表：含软删除，deleted 标记正确，字段够前端渲染状态胶囊")
    void userSitesShape() throws Exception {
        mvc(admin()).perform(get("/api/admin/users/u_2/sites"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.length()").value(2))
                // 第一行：还活着的站点
                .andExpect(jsonPath("$.data[0].id").value("site_1"))
                .andExpect(jsonPath("$.data[0].slug").value("night-sky"))
                .andExpect(jsonPath("$.data[0].name").value("夜航星座馆"))
                .andExpect(jsonPath("$.data[0].status").value("PUBLISHED"))
                .andExpect(jsonPath("$.data[0].visits").value(12))
                .andExpect(jsonPath("$.data[0].deployVersion").value(3))
                .andExpect(jsonPath("$.data[0].category").value("数字艺术"))
                .andExpect(jsonPath("$.data[0].publishedAt").value("2026-01-05T00:00:00Z"))
                .andExpect(jsonPath("$.data[0].deleted").value(false))
                // 第二行：软删除的站点（status 是 DELETED，deleted=true）
                .andExpect(jsonPath("$.data[1].status").value("DELETED"))
                .andExpect(jsonPath("$.data[1].deleted").value(true));
    }

    // ------------------------------------------------------------ GET /users/{id}/sessions

    @Test
    @DisplayName("★ 会话列表：标题 / 引擎 / 模型 / 消息数 / token / 时间都在一行里")
    void userSessionsShape() throws Exception {
        mvc(admin()).perform(get("/api/admin/users/u_2/sessions"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.length()").value(1))
                .andExpect(jsonPath("$.data[0].id").value("ses_1"))
                .andExpect(jsonPath("$.data[0].title").value("夜航星座馆 · 第一版"))
                .andExpect(jsonPath("$.data[0].agentId").value("dsh"))
                .andExpect(jsonPath("$.data[0].modelId").value("deepseek-flash"))
                .andExpect(jsonPath("$.data[0].siteId").value("site_1"))
                .andExpect(jsonPath("$.data[0].messageCount").value(4))
                .andExpect(jsonPath("$.data[0].tokens").value(880))
                .andExpect(jsonPath("$.data[0].updatedAt").value("2026-02-01T00:00:00Z"));
    }

    // ------------------------------------------------------------ GET /sessions/{id}/messages

    @Test
    @DisplayName("★ 会话内容：seq 升序下发，events 是工具事件数组（前端折叠展示）")
    void sessionMessagesShape() throws Exception {
        mvc(admin()).perform(get("/api/admin/sessions/ses_1/messages"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.length()").value(2))
                .andExpect(jsonPath("$.data[0].id").value("m_1"))
                .andExpect(jsonPath("$.data[0].seq").value(1))
                .andExpect(jsonPath("$.data[0].role").value("user"))
                .andExpect(jsonPath("$.data[0].content").value("帮我做一个星座站"))
                // 用户消息没有工具事件：空数组，不是 null
                .andExpect(jsonPath("$.data[0].events.length()").value(0))
                .andExpect(jsonPath("$.data[1].seq").value(2))
                .andExpect(jsonPath("$.data[1].role").value("assistant"))
                .andExpect(jsonPath("$.data[1].events.length()").value(1))
                .andExpect(jsonPath("$.data[1].events[0].kind").value("write"))
                .andExpect(jsonPath("$.data[1].events[0].title").value("写入 index.html"))
                .andExpect(jsonPath("$.data[1].events[0].status").value("done"))
                .andExpect(jsonPath("$.data[1].events[0].duration").value(120))
                // 消息级没有 token 字段（那个数根本没落库），别凭空补一个 0
                .andExpect(jsonPath("$.data[0].tokens").doesNotExist());
    }

    @Test
    @DisplayName("会话不存在：服务层抛 SESSION_NOT_FOUND → 404")
    void sessionMessagesNotFound() throws Exception {
        RecordingAdmin admin = new RecordingAdmin();
        admin.missingSession = "ses_404";

        mvc(admin(), admin).perform(get("/api/admin/sessions/ses_404/messages"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value(40006));
    }

    // ------------------------------------------------------------ 装配

    private static MockMvc mvc(User user) {
        return mvc(user, new RecordingAdmin());
    }

    private static MockMvc mvc(User user, AdminService admin) {
        return MockMvcBuilders
                .standaloneSetup(new AdminController(new FakeAuth(user), admin))
                .setControllerAdvice(new GlobalExceptionHandler())
                .build();
    }

    private static User admin() {
        return user(Role.ADMIN);
    }

    private static User normalUser() {
        return user(Role.USER);
    }

    private static User user(Role role) {
        User user = new User();
        user.setId("u_1");
        user.setEmail("lin@loom.local");
        user.setNickname("林知夏");
        user.setRole(role);
        return user;
    }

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

    /** 记录管理动作、返回固定形状，不碰库 */
    private static final class RecordingAdmin extends AdminService {
        private final List<String> updates = new ArrayList<>();
        private final List<String> grants = new ArrayList<>();
        /** 非空时，读这个会话的消息会抛 404 */
        private String missingSession;

        RecordingAdmin() {
            super(null, null, null, null, null, null, null, null, null);
        }

        @Override
        public AdminDtos.AdminUserView updateUser(
                User actor, String userId, AdminDtos.UpdateUserRequest request
        ) {
            // 三态要区分开：没传 = absent，显式 null = null，数字 = 数值本身
            String quota = !request.hasQuotaLimit() ? "absent" : String.valueOf(request.quotaLimitValue());
            // 契约里"额度必须是整数"这条也在这里被走到（服务层的真实实现同样先调它）
            request.quotaLimitValue();
            updates.add(userId + ":" + request.siteLimit() + ":" + request.nickname() + ":" + quota);

            // 这个假用户"原本就有 200 万专属额度"：没传 quotaLimit 时要原样保留，
            // 传了 null 才是恢复全局默认（默认值 500000）。
            // 两个分支都必须是 Long：三元里混进 long 会把 null 拆箱成 NPE
            Long nextQuota = request.hasQuotaLimit() ? request.quotaLimitValue() : Long.valueOf(2_000_000L);
            return new AdminDtos.AdminUserView("u_2", "member@loom.local",
                    request.nickname() == null ? "普通成员" : request.nickname(),
                    "member", "USER", false, 2,
                    request.siteLimit() == null ? 2 : request.siteLimit(),
                    1, "2026-01-01T00:00:00Z",
                    nextQuota,
                    nextQuota == null ? 500_000L : nextQuota.longValue());
        }

        @Override
        public AdminDtos.AdminUserView grantQuota(
                User actor, String userId, Long tokens, String reason
        ) {
            grants.add(userId + ":" + tokens + ":" + reason);
            return new AdminDtos.AdminUserView("u_2", "member@loom.local", "普通成员",
                    "member", "USER", false, 2, 2, 1, "2026-01-01T00:00:00Z",
                    2_000_000L, 2_000_000L);
        }

        @Override
        public List<AdminDtos.AdminUserSiteView> userSites(String userId) {
            return List.of(
                    new AdminDtos.AdminUserSiteView("site_1", "night-sky", "夜航星座馆",
                            "PUBLISHED", 12, 3, "数字艺术", "2026-01-01T00:00:00Z",
                            "2026-01-05T00:00:00Z", false),
                    new AdminDtos.AdminUserSiteView("site_2", "old-one", "删掉的站",
                            "DELETED", 0, 0, "个人作品", "2025-12-01T00:00:00Z",
                            null, true));
        }

        @Override
        public List<AdminDtos.AdminSessionView> userSessions(String userId) {
            return List.of(new AdminDtos.AdminSessionView("ses_1", "夜航星座馆 · 第一版",
                    "dsh", "deepseek-flash", "site_1", 4, 880,
                    "2026-01-02T00:00:00Z", "2026-02-01T00:00:00Z"));
        }

        @Override
        public List<AdminDtos.AdminMessageView> sessionMessages(String sessionId) {
            if (sessionId.equals(missingSession)) {
                throw new com.loom.common.api.BizException(
                        com.loom.common.api.ErrorCode.SESSION_NOT_FOUND);
            }
            return List.of(
                    new AdminDtos.AdminMessageView("m_1", 1, "user", "帮我做一个星座站",
                            List.of(), "2026-02-01T00:00:01Z"),
                    new AdminDtos.AdminMessageView("m_2", 2, "assistant", "做好了。",
                            List.of(new ToolEvent("ev_1", ToolEvent.KIND_WRITE,
                                    "写入 index.html", "public/index.html", "done", 120)),
                            "2026-02-01T00:00:09Z"));
        }
    }
}
