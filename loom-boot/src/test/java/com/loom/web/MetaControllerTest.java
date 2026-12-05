package com.loom.web;

import com.loom.config.DemoAccountProperties;
import com.loom.site.model.SiteCategory;
import com.loom.site.service.CategoryService;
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
 * {@code /api/meta} 与 {@code /api/public/*} 的契约测试。
 *
 * <p>纯 MockMvc（standalone，不起 Spring 上下文、不连库）：这两个接口没有业务逻辑，
 * 价值全在<b>契约</b>与<b>数据边界</b>上：
 * <ul>
 *   <li>{@code protocols} / {@code statuses} 是取值全集，前端直接按 id 查表；
 *       状态文案或 tone 丢了，「我的站点」的状态胶囊就退化成原始 id（{@code PUBLISHED}）；</li>
 *   <li>{@code categories} 必须是<b>数组</b>（空也要给数组，不能给 null）；</li>
 *   <li>登录版与未登录版<b>同形</b>，只是分类口径不同；</li>
 *   <li>公开接口里<b>不能</b>出现引擎 / 模型 —— 那是登录后的目录。</li>
 * </ul>
 */
class MetaControllerTest {

    private final User user = user("u_1");

    private MockMvc loggedIn(List<String> categories) {
        return MockMvcBuilders.standaloneSetup(
                new MetaController(new FakeAuth(user), new FakeCategories(categories))).build();
    }

    private MockMvc anonymous(List<String> categories, DemoAccountProperties demo) {
        return MockMvcBuilders.standaloneSetup(
                new PublicMetaController(new FakeCategories(categories), demo)).build();
    }

    private static User user(String id) {
        User user = new User();
        user.setId(id);
        user.setEmail("lin@loom.local");
        user.setNickname("林知夏");
        user.setSiteLimit(2);
        return user;
    }

    private static DemoAccountProperties demo(boolean seeded) {
        return new DemoAccountProperties(seeded, "lin@loom.local", "loom1234", "林知夏");
    }

    @Test
    @DisplayName("★ 登录版：protocols / protocolDetails / statuses / categories 四件套齐全")
    void metaCarriesAllStaticMetadata() throws Exception {
        loggedIn(List.of("生活方式", "我的花园")).perform(get("/api/meta"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andExpect(jsonPath("$.data.protocols").isArray())
                .andExpect(jsonPath("$.data.protocols[0]").value("OPENAI"))
                .andExpect(jsonPath("$.data.protocolDetails[0].id").value("OPENAI"))
                .andExpect(jsonPath("$.data.protocolDetails[0].displayName").value("OpenAI 兼容"))
                .andExpect(jsonPath("$.data.statuses").isArray())
                .andExpect(jsonPath("$.data.categories[0]").value("生活方式"))
                .andExpect(jsonPath("$.data.categories[1]").value("我的花园"));
    }

    @Test
    @DisplayName("★ 状态全集与文案：PUBLISHED 必须有中文 label 与配色 tone（胶囊不许退化成 id）")
    void statusesCarryLabelAndTone() throws Exception {
        loggedIn(List.of()).perform(get("/api/meta"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.statuses.length()").value(5))
                .andExpect(jsonPath("$.data.statuses[0].id").value("DRAFT"))
                .andExpect(jsonPath("$.data.statuses[2].id").value("PUBLISHED"))
                .andExpect(jsonPath("$.data.statuses[2].label").value("已公开"))
                .andExpect(jsonPath("$.data.statuses[2].tone").value("running"));
    }

    @Test
    @DisplayName("★ 分类为空时给空数组，不给 null —— 前端直接遍历")
    void emptyCategoriesStayAnArray() throws Exception {
        loggedIn(List.of()).perform(get("/api/meta"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.categories").isArray())
                .andExpect(jsonPath("$.data.categories.length()").value(0));
    }

    @Test
    @DisplayName("★ 未登录版：同形的静态元数据（只有公共分类），且不含引擎 / 模型")
    void publicMetaIsStaticMetadataOnly() throws Exception {
        anonymous(List.of("生活方式"), demo(true)).perform(get("/api/public/meta"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.protocols[0]").value("OPENAI"))
                .andExpect(jsonPath("$.data.statuses[2].label").value("已公开"))
                .andExpect(jsonPath("$.data.categories[0]").value("生活方式"))
                // 公开元数据里不该再出现目录字段：那些是登录后的 /api/agents 与 /api/models
                .andExpect(jsonPath("$.data.engines").doesNotExist())
                .andExpect(jsonPath("$.data.models").doesNotExist())
                .andExpect(jsonPath("$.data.demoAccount").doesNotExist());
    }

    @Test
    @DisplayName("★ 演示账号：开种子时给一份，关种子时 data 为 null（前端据此隐藏入口）")
    void demoAccountFollowsSeedFlag() throws Exception {
        anonymous(List.of(), demo(true)).perform(get("/api/public/demo"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.email").value("lin@loom.local"))
                .andExpect(jsonPath("$.data.password").value("loom1234"))
                .andExpect(jsonPath("$.data.displayName").value("林知夏"));

        anonymous(List.of(), demo(false)).perform(get("/api/public/demo"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andExpect(jsonPath("$.data").doesNotExist());
    }

    @Test
    @DisplayName("★ 登录版按当前用户取分类：调用方必须把 ownerId 传下去")
    void metaAsksCategoriesForTheCurrentUser() throws Exception {
        FakeCategories categories = new FakeCategories(List.of("生活方式"));
        MockMvc mvc = MockMvcBuilders.standaloneSetup(
                new MetaController(new FakeAuth(user), categories)).build();

        mvc.perform(get("/api/meta")).andExpect(status().isOk());

        assertThat(categories.askedFor).isEqualTo("u_1");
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

    /** 分类清单固定；记录被问的是谁，库访问一律视为越界 */
    private static final class FakeCategories extends CategoryService {
        private final List<String> labels;
        private String askedFor;

        FakeCategories(List<String> labels) {
            super(null);
            this.labels = labels;
        }

        @Override
        public List<String> labelsFor(String ownerId) {
            askedFor = ownerId;
            return labels;
        }

        @Override
        public List<String> publicLabels() {
            askedFor = null;
            return labels;
        }

        @Override
        public List<SiteCategory> all() {
            throw new AssertionError("元数据接口不该直接读全表：可见性由 labelsFor / publicLabels 决定");
        }
    }
}
