package com.loom.admin.controller;

import com.loom.admin.dto.AdminDtos;
import com.loom.admin.service.AdminService;
import com.loom.common.api.GlobalExceptionHandler;
import com.loom.common.api.PageQuery;
import com.loom.common.api.PageResult;
import com.loom.user.model.Role;
import com.loom.user.model.User;
import com.loom.user.service.AuthService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * {@code GET /api/admin/deployments} 的 HTTP 契约：<b>一个站点一行</b> + <b>分页</b>。
 *
 * <p>前端直接遍历 {@code data.items} 渲染表格，所以形状要钉住：
 * 站点身份（{@code siteId/slug/name}）、站点当前状态（决定「下线」按钮出不出现）、
 * 最近一次上线（版本 + 状态）、上线次数与最后上线时间。
 *
 * <p>分页三件套（{@code total/page/size/pages}）也必须下发：{@code total} 是<b>站点数</b>，
 * 不是记录数 —— 一个站点有 10 次上线也只算 1。
 *
 * <p>反向也钉住：旧形状里那些"一次上线一行"的字段（{@code id} / {@code url} /
 * {@code message} / {@code createdAt}）<b>不再下发</b>，否则前端会以为还能按记录展示。
 * 真正的聚合规则（排除已删站点 / 排除 REMOVED / 次数 / 站点维度分页）在
 * {@code AdminDeploymentsTest}，那边打真实库。
 */
class AdminDeploymentsControllerTest {

    @Test
    @DisplayName("★ 部署记录：按站点聚合的形状 + 分页字段（不是一次上线一行）")
    void deploymentsAreAggregatedPerSite() throws Exception {
        mvc(admin()).perform(get("/api/admin/deployments")
                        .param("page", "0")
                        .param("size", "2"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andExpect(jsonPath("$.data.items.length()").value(2))
                .andExpect(jsonPath("$.data.total").value(2))
                .andExpect(jsonPath("$.data.page").value(0))
                .andExpect(jsonPath("$.data.size").value(2))
                .andExpect(jsonPath("$.data.pages").value(1))
                .andExpect(jsonPath("$.data.items[0].siteId").value("site_1"))
                .andExpect(jsonPath("$.data.items[0].slug").value("senye"))
                .andExpect(jsonPath("$.data.items[0].name").value("森野花房"))
                .andExpect(jsonPath("$.data.items[0].ownerNickname").value("林知夏"))
                .andExpect(jsonPath("$.data.items[0].siteStatus").value("PUBLISHED"))
                .andExpect(jsonPath("$.data.items[0].latestVersion").value(2))
                .andExpect(jsonPath("$.data.items[0].latestStatus").value("LIVE"))
                .andExpect(jsonPath("$.data.items[0].files").value(3))
                .andExpect(jsonPath("$.data.items[0].bytes").value(4345))
                .andExpect(jsonPath("$.data.items[0].deployCount").value(2))
                .andExpect(jsonPath("$.data.items[0].lastDeployedAt").exists())
                // 漂移标记：这个假数据里没有磁盘，所以两条都是"一致"（drift=false）
                .andExpect(jsonPath("$.data.items[0].drift").value(false))
                .andExpect(jsonPath("$.data.items[0].driftReason").doesNotExist())
                // 旧形状的"每一次"字段不该再出现
                .andExpect(jsonPath("$.data.items[0].id").doesNotExist())
                .andExpect(jsonPath("$.data.items[0].url").doesNotExist())
                .andExpect(jsonPath("$.data.items[0].message").doesNotExist())
                .andExpect(jsonPath("$.data.items[0].createdAt").doesNotExist())
                // 只有撤除记录的站点：上线次数 0
                // （latestVersion / latestStatus / lastDeployedAt 为 null；
                //  生产配置 spring.jackson.default-property-inclusion=non_null 下这三个字段直接不出现，
                //  所以这里不断言"是 null 还是不存在"，那只是序列化配置的差别。
                //  它们的取值语义由 AdminDeploymentsTest 在服务层钉住。）
                .andExpect(jsonPath("$.data.items[1].siteId").value("site_2"))
                .andExpect(jsonPath("$.data.items[1].siteStatus").value("READY"))
                .andExpect(jsonPath("$.data.items[1].deployCount").value(0));
    }

    @Test
    @DisplayName("★ size 越界被夹到 100：999 传进来，服务层拿到的是 100")
    void oversizedSizeIsClamped() throws Exception {
        RecordingAdmin admin = new RecordingAdmin();

        mvc(admin(), admin).perform(get("/api/admin/deployments").param("size", "999"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.size").value(100));

        assertThat(admin.lastQuery.size()).isEqualTo(100);
        assertThat(admin.lastQuery.page()).isZero();
    }

    @Test
    @DisplayName("★ page 为负当 0：不报错，也不会算出负偏移量")
    void negativePageFallsBackToZero() throws Exception {
        RecordingAdmin admin = new RecordingAdmin();

        mvc(admin(), admin).perform(get("/api/admin/deployments").param("page", "-5"))
                .andExpect(status().isOk());

        assertThat(admin.lastQuery.page()).isZero();
        assertThat(admin.lastQuery.size()).isEqualTo(PageQuery.DEFAULT_SIZE);
    }

    @Test
    @DisplayName("普通用户看不到部署记录（403）")
    void ordinaryUserIsForbidden() throws Exception {
        mvc(user(Role.USER)).perform(get("/api/admin/deployments"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value(10004));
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

    /**
     * 固定两份数据（一个正常站点 + 一个只剩撤除记录的站点），
     * 并记下服务层收到的分页参数 —— 参数夹紧发生在 Controller 里，必须从这里看。
     *
     * <p>{@code drift / driftReason} 传 {@code false / null}：这里只钉 HTTP 形状，
     * 真正的漂移判定（磁盘上有没有 {@code deploy/s/{slug}/index.html}）在
     * {@code AdminDeploymentsTest} 里打真实数据库 + 真实目录。
     */
    private static final class RecordingAdmin extends AdminService {

        private PageQuery lastQuery;

        RecordingAdmin() {
            super(null, null, null, null, null, null, null, null, null);
        }

        @Override
        public PageResult<AdminDtos.DeploymentView> deployments(PageQuery query) {
            lastQuery = query;
            return PageResult.of(
                    List.of(
                            new AdminDtos.DeploymentView("site_1", "senye", "森野花房", "林知夏",
                                    "PUBLISHED", 2, "LIVE", 3, 4345, 2, "2026-12-05T04:20:00Z",
                                    false, null),
                            new AdminDtos.DeploymentView("site_2", "rm-only", "撤下来的站", "林知夏",
                                    "READY", null, null, 0, 0, 0, null, false, null)),
                    2L, query.page(), query.size());
        }
    }
}
