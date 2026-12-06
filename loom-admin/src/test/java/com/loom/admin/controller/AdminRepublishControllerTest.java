package com.loom.admin.controller;

import com.loom.admin.dto.AdminDtos;
import com.loom.admin.service.AdminService;
import com.loom.common.api.GlobalExceptionHandler;
import com.loom.common.api.PageQuery;
import com.loom.common.api.PageResult;
import com.loom.site.dto.SiteDtos;
import com.loom.user.model.Role;
import com.loom.user.model.User;
import com.loom.user.service.AuthService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 重新上线审批三件套的 HTTP 契约（{@code /api/admin/sites/...}）。
 *
 * <p>纯 MockMvc（不起 Spring 上下文、不连库），但挂上了真实的
 * {@link GlobalExceptionHandler}：错误码 ↔ HTTP 状态 ↔ 消息信封的映射与生产一致。
 * 真实库上的状态流转证据在 {@code AdminServiceTest}（审批后 PUBLISHED、驳回后仍 BLOCKED、
 * 审计留痕）与 {@code SiteServiceTest}（产物缺失时保持 BLOCKED）。
 *
 * <p>这三个接口都是<b>管理员专属</b>：普通用户必须 403，而且驳回的理由是<b>必填</b>
 * —— 它会覆盖站点的 {@code offline_reason}，留空等于告诉作者"就是不告诉你为什么"。
 */
class AdminRepublishControllerTest {

    @Test
    @DisplayName("★ 待审核列表：分页形状（items/total/page/size/pages），字段齐全供前端遍历")
    void pendingRepublishReturnsQueue() throws Exception {
        mvc(admin()).perform(get("/api/admin/sites/pending-republish")
                        .param("page", "0")
                        .param("size", "10"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andExpect(jsonPath("$.data.items.length()").value(1))
                .andExpect(jsonPath("$.data.total").value(1))
                .andExpect(jsonPath("$.data.page").value(0))
                .andExpect(jsonPath("$.data.size").value(10))
                .andExpect(jsonPath("$.data.pages").value(1))
                .andExpect(jsonPath("$.data.items[0].siteId").value("site_1"))
                .andExpect(jsonPath("$.data.items[0].name").value("夜航星座馆"))
                .andExpect(jsonPath("$.data.items[0].slug").value("night-sky"))
                .andExpect(jsonPath("$.data.items[0].ownerNickname").value("林知夏"))
                .andExpect(jsonPath("$.data.items[0].offlineReason").value("违规内容"))
                .andExpect(jsonPath("$.data.items[0].republishNote").value("已经整改"));
    }

    @Test
    @DisplayName("★ 普通用户调审批接口一律 403（不是 404，也不是 200）")
    void ordinaryUserIsForbidden() throws Exception {
        MockMvc mvc = mvc(normalUser());

        mvc.perform(get("/api/admin/sites/pending-republish"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value(10004));
        mvc.perform(post("/api/admin/sites/site_1/approve-republish"))
                .andExpect(status().isForbidden());
        mvc.perform(post("/api/admin/sites/site_1/reject-republish")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"reason\":\"不行\"}"))
                .andExpect(status().isForbidden());
    }

    @Test
    @DisplayName("★ 同意：不需要 body，返回站点的 SiteView（status=PUBLISHED）")
    void approveReturnsSiteView() throws Exception {
        RecordingAdmin admin = new RecordingAdmin();

        mvc(admin(), admin).perform(post("/api/admin/sites/site_1/approve-republish"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.id").value("site_1"))
                .andExpect(jsonPath("$.data.status").value("PUBLISHED"))
                .andExpect(jsonPath("$.data.offlineReason").doesNotExist());

        assertThat(admin.approved).containsExactly("site_1");
    }

    @Test
    @DisplayName("★ 驳回：理由必填 —— 空 body / 空白理由都是 400，不会走到服务层")
    void rejectRequiresReason() throws Exception {
        RecordingAdmin admin = new RecordingAdmin();

        mvc(admin()).perform(post("/api/admin/sites/site_1/reject-republish"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value(10001));

        mvc(admin()).perform(post("/api/admin/sites/site_1/reject-republish")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"reason\":\"   \"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value(10001))
                .andExpect(jsonPath("$.message").value("reason 请填写驳回理由"));

        assertThat(admin.rejected).isEmpty();
    }

    @Test
    @DisplayName("★ 驳回：理由原样传给服务层（它会覆盖站点的下线原因）")
    void rejectPassesReasonDown() throws Exception {
        RecordingAdmin admin = new RecordingAdmin();

        mvc(admin(), admin).perform(post("/api/admin/sites/site_1/reject-republish")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"reason\":\"仍有侵权内容\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("BLOCKED"));

        assertThat(admin.rejected).containsExactly("site_1:仍有侵权内容");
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

    private static SiteDtos.SiteView view(String status, String offlineReason) {
        return new SiteDtos.SiteView("site_1", "夜航星座馆", "night-sky", null, "描述", "数字艺术",
                status, null, null, null, "/s/night-sky/", "/api/sites/site_1/preview/", "u_1",
                1, 0, null, null, null, offlineReason, null, null, null);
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

    /** 记录审批动作，不碰库 */
    private static final class RecordingAdmin extends AdminService {
        private final List<String> approved = new java.util.ArrayList<>();
        private final List<String> rejected = new java.util.ArrayList<>();

        RecordingAdmin() {
            super(null, null, null, null, null, null, null, null, null);
        }

        @Override
        public PageResult<AdminDtos.PendingRepublishView> pendingRepublish(PageQuery query) {
            return PageResult.of(List.of(new AdminDtos.PendingRepublishView("site_1", "夜航星座馆",
                            "night-sky", "林知夏", "违规内容", "2026-12-05T04:00:00Z",
                            "2026-12-05T05:00:00Z", "已经整改")),
                    1L, query.page(), query.size());
        }

        @Override
        public SiteDtos.SiteView approveRepublish(User actor, String siteId) {
            approved.add(siteId);
            return view("PUBLISHED", null);
        }

        @Override
        public SiteDtos.SiteView rejectRepublish(User actor, String siteId, String reason) {
            rejected.add(siteId + ":" + reason);
            return view("BLOCKED", reason);
        }
    }
}
