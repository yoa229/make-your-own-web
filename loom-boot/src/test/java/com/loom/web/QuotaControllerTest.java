package com.loom.web;

import com.loom.agent.service.SessionService;
import com.loom.site.dto.SiteDtos;
import com.loom.site.service.SiteService;
import com.loom.user.model.User;
import com.loom.user.service.AuthService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.util.List;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * {@code GET /api/users/me/quota} 的契约测试。
 *
 * <p>纯 MockMvc（standalone，不起 Spring 上下文、不连库）：这个接口本身没有业务逻辑，
 * 它的价值全在<b>契约</b>上 —— 字段名、数字来源、夹零规则。前端的
 * `AppSidebar` / `AppTopbar` / `SitesView` / `SettingsView` 直接读这四个字段，
 * 名字或来源写错一个，页面上显示的位置数就会骗人。
 *
 * <h3>为什么用假实现而不是 mock 框架</h3>
 * 本测试只需要「返回固定计数的 Service」。用假的子类手写两行，
 * 比引入 mock 框架（需要运行时字节码自附加，在受限环境里会失败）更稳，
 * 也让断言更直接：{@link FakeSites#listOwned} 一旦被调用就直接让用例失败。
 *
 * <h3>三条产品规则</h3>
 * <ol>
 *   <li>已用位置 = 后端的 {@code countByOwner}，<b>不是</b>站点数组长度；</li>
 *   <li>剩余位置 = {@code max(0, siteLimit - sitesUsed)}，永远不会是负数；</li>
 *   <li>会话数同样来自后端计数。</li>
 * </ol>
 *
 * <p>「软删除的站点不计入已用」是 {@code countByOwner} 的口径
 * （{@code deleted_at IS NULL}），本接口委托它来保证；真实库上的证据在
 * {@code SiteServiceTest.countByOwnerIgnoresSoftDeleted}。
 */
class QuotaControllerTest {

    private MockMvc mvc;
    private User user;

    @BeforeEach
    void setUp() {
        user = user("u_1", 2);
    }

    private User user(String id, int siteLimit) {
        User user = new User();
        user.setId(id);
        user.setEmail("lin@loom.local");
        user.setNickname("林知夏");
        user.setSiteLimit(siteLimit);
        return user;
    }

    /** 起一个把计数值固定的控制器；站点列表口径一律拒绝访问 */
    private void boot(long sitesUsed, long sessionsCount, User owner) {
        mvc = MockMvcBuilders.standaloneSetup(new QuotaController(
                new FakeAuth(owner),
                new FakeSites(sitesUsed),
                new FakeSessions(sessionsCount))).build();
    }

    @Test
    @DisplayName("★ 契约：sitesUsed / siteLimit / sessions / siteSlotsLeft 四个字段都来自后端计数")
    void quotaMatchesBackendCounts() throws Exception {
        boot(2, 4, user);

        mvc.perform(get("/api/users/me/quota"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andExpect(jsonPath("$.data.sitesUsed").value(2))
                .andExpect(jsonPath("$.data.siteLimit").value(2))
                .andExpect(jsonPath("$.data.sessions").value(4))
                .andExpect(jsonPath("$.data.siteSlotsLeft").value(0));
    }

    @Test
    @DisplayName("★ 站点没满时剩余位置 = 上限 - 已用")
    void slotsLeftIsRemainder() throws Exception {
        boot(2, 1, user("u_1", 5));

        mvc.perform(get("/api/users/me/quota"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.sitesUsed").value(2))
                .andExpect(jsonPath("$.data.siteLimit").value(5))
                .andExpect(jsonPath("$.data.siteSlotsLeft").value(3));
    }

    @Test
    @DisplayName("★ 上限被调小（已用 > 上限）时剩余位置夹到 0，不给前端负数")
    void slotsLeftIsNeverNegative() throws Exception {
        // 管理员把上限从 5 调到 2，用户手里还留着 3 个站点：历史数据可以超限
        boot(3, 0, user("u_1", 2));

        mvc.perform(get("/api/users/me/quota"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.sitesUsed").value(3))
                .andExpect(jsonPath("$.data.siteLimit").value(2))
                .andExpect(jsonPath("$.data.siteSlotsLeft").value(0));
    }

    @Test
    @DisplayName("★ 已用位置只数 countByOwner：列表口径根本不参与（一旦被调用用例就失败）")
    void sitesUsedNeverComesFromTheList() throws Exception {
        boot(1, 2, user("u_1", 2));

        mvc.perform(get("/api/users/me/quota"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.sitesUsed").value(1))
                .andExpect(jsonPath("$.data.siteSlotsLeft").value(1));
    }

    // ------------------------------------------------------------ 假实现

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

    /** 计数固定；{@code listOwned} 是危险的（会把历史数据算进去），调用即失败 */
    private static final class FakeSites extends SiteService {
        private final long counted;

        FakeSites(long counted) {
            super(null, null, null, null, null, null, null, null, null);
            this.counted = counted;
        }

        @Override
        public long countByOwner(String ownerId) {
            return counted;
        }

        @Override
        public List<SiteDtos.SiteView> listOwned(String ownerId) {
            throw new AssertionError("配额不许数列表：已用位置必须来自 countByOwner");
        }

        @Override
        public List<com.loom.site.model.Site> findByOwner(String ownerId) {
            throw new AssertionError("配额不许数列表：已用位置必须来自 countByOwner");
        }
    }

    /** 会话数固定；会话列表同样不参与计数 */
    private static final class FakeSessions extends SessionService {
        private final long counted;

        FakeSessions(long counted) {
            // 最后一个参数是 AttachmentService：这个替身只回答"会话数"，
            // 附件那一路在这些断言里根本不会被走到，所以给 null
            super(null, null, null, null);
            this.counted = counted;
        }

        @Override
        public long countByOwner(String ownerId) {
            return counted;
        }

        @Override
        public List<com.loom.agent.model.ChatSession> listOwned(String ownerId) {
            throw new AssertionError("配额不许数会话列表：会话数必须来自 countByOwner");
        }
    }
}
