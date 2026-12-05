package com.loom.site.controller;

import com.loom.common.api.PageQuery;
import com.loom.common.api.PageResult;
import com.loom.site.dto.SiteDtos;
import com.loom.site.service.SiteService;
import com.loom.user.model.User;
import com.loom.user.service.AuthService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * {@code X-Visit-Path} 的过滤规则 + 「把当前访客交给计数」的接线。
 *
 * <p>过滤规则部分是纯函数测试（不起 Spring、不连库）：规则本身就是这个接口的契约，
 * 写错一个字就会"一次访问被算成十几次"或者"访问量永远是 0"。
 *
 * <p>规则只有两条会被计数：
 * <pre>
 *   /s/&lt;slug&gt;/
 *   /s/&lt;slug&gt;/index.html
 * </pre>
 * 其余（子资源、深层路径、没有结尾斜杠、别的路径前缀）一律忽略。
 */
class PublicSiteControllerTest {

    @Test
    @DisplayName("★ 只有站点首页计数：/s/<slug>/ 与 /s/<slug>/index.html")
    void countsOnlyHomepage() {
        assertThat(PublicSiteController.slugsFromVisitPath("/s/real-ai/"))
                .contains("real-ai");
        assertThat(PublicSiteController.slugsFromVisitPath("/s/real-ai/index.html"))
                .contains("real-ai");
    }

    @Test
    @DisplayName("★ 子资源一律不计数：css / js / 图片 / 深层路径")
    void ignoresSubResources() {
        assertThat(PublicSiteController.slugsFromVisitPath("/s/real-ai/styles.css")).isEmpty();
        assertThat(PublicSiteController.slugsFromVisitPath("/s/real-ai/app.js")).isEmpty();
        assertThat(PublicSiteController.slugsFromVisitPath("/s/real-ai/logo.png")).isEmpty();
        assertThat(PublicSiteController.slugsFromVisitPath("/s/real-ai/assets/app.js")).isEmpty();
        assertThat(PublicSiteController.slugsFromVisitPath("/s/real-ai/about.html")).isEmpty();
        assertThat(PublicSiteController.slugsFromVisitPath("/s/real-ai/sub/index.html")).isEmpty();
    }

    @Test
    @DisplayName("不是 /s/ 前缀、没有结尾斜杠、空 header 都不计数")
    void ignoresForeignPaths() {
        assertThat(PublicSiteController.slugsFromVisitPath("/api/meta")).isEmpty();
        assertThat(PublicSiteController.slugsFromVisitPath("/s/real-ai")).isEmpty();
        assertThat(PublicSiteController.slugsFromVisitPath("/s/")).isEmpty();
        assertThat(PublicSiteController.slugsFromVisitPath("/")).isEmpty();
        assertThat(PublicSiteController.slugsFromVisitPath("")).isEmpty();
        assertThat(PublicSiteController.slugsFromVisitPath(null)).isEmpty();
    }

    @Test
    @DisplayName("可疑 slug（大小写、.. 、斜杠）不计数")
    void rejectsUnsafeSlugs() {
        assertThat(PublicSiteController.slugsFromVisitPath("/s/../etc/passwd/")).isEmpty();
        assertThat(PublicSiteController.slugsFromVisitPath("/s/Real-AI/")).isEmpty();
        assertThat(PublicSiteController.slugsFromVisitPath("/s/a b/")).isEmpty();
        assertThat(PublicSiteController.slugsFromVisitPath("/s/x%2e%2e/")).isEmpty();
    }

    @Test
    @DisplayName("查询串与锚点不影响判定（/s/x/?from=wx 仍然算一次首页访问）")
    void toleratesQueryAndFragment() {
        assertThat(PublicSiteController.slugsFromVisitPath("/s/real-ai/?from=wx"))
                .contains("real-ai");
        assertThat(PublicSiteController.slugsFromVisitPath("/s/real-ai/index.html#top"))
                .contains("real-ai");
        // 子资源带查询串仍然不计数
        assertThat(PublicSiteController.slugsFromVisitPath("/s/real-ai/styles.css?v=2")).isEmpty();
    }

    @Test
    @DisplayName("Nginx 可能传完整 URL：只认路径部分")
    void rejectsAbsoluteUrl() {
        assertThat(PublicSiteController.slugsFromVisitPath("http://loom.local/s/real-ai/")).isEmpty();
    }

    // ------------------------------------------------------------ 主人不计数（控制器接线）

    /**
     * 计数的<b>排除主人</b>规则落在 {@code SiteService.registerVisitBySlug(slug, visitorId)}，
     * 控制器这一层唯一的责任是"把当前访客 id 传下去"。这里盯的就是这条接线：
     * 传错（永远传 null）访问量照样涨，主人自己刷新也会被算成一次访问。
     *
     * <p>真实 Security 上下文（session 里恢复登录态）的行为见
     * {@link VisitOwnerExclusionTest}；真实 HTTP 的证据见验收 curl。
     */
    @Test
    @DisplayName("★ 登录用户访问：把当前用户 id 传给计数（由服务层排除主人）")
    void visitPassesTheLoggedInUserId() throws Exception {
        RecordingSites sites = new RecordingSites();

        mvc(new FakeAuth(user("u_1")), sites)
                .perform(post("/api/public/visit").header("X-Visit-Path", "/s/real-ai/"))
                .andExpect(status().isOk());

        assertThat(sites.calls).containsExactly("real-ai<-u_1");
    }

    @Test
    @DisplayName("★ 未登录访问：访客 id 传 null，照常计数")
    void visitForAnonymousHasNoVisitor() throws Exception {
        RecordingSites sites = new RecordingSites();

        mvc(new FakeAuth(null), sites)
                .perform(post("/api/public/visit").header("X-Visit-Path", "/s/real-ai/index.html"))
                .andExpect(status().isOk());

        assertThat(sites.calls).containsExactly("real-ai<-null");
    }

    @Test
    @DisplayName("子资源 / 非法路径：连计数方法都不调用")
    void visitDoesNotCallServiceForSubResources() throws Exception {
        RecordingSites sites = new RecordingSites();

        mvc(new FakeAuth(user("u_1")), sites)
                .perform(post("/api/public/visit").header("X-Visit-Path", "/s/real-ai/app.js"))
                .andExpect(status().isOk());

        assertThat(sites.calls).isEmpty();
    }

    @Test
    @DisplayName("★ 取当前用户出错也必须 200：统计挂掉不能影响访问")
    void visitSwallowsFailures() throws Exception {
        RecordingSites sites = new RecordingSites();
        AuthService exploding = new FakeAuth(user("u_1")) {
            @Override
            public Optional<User> current() {
                throw new IllegalStateException("session store down");
            }
        };

        mvc(exploding, sites)
                .perform(post("/api/public/visit").header("X-Visit-Path", "/s/real-ai/"))
                .andExpect(status().isOk());

        assertThat(sites.calls).isEmpty();
    }

    // ------------------------------------------------------------ 网站中心 / 分类的分页契约

    /**
     * {@code GET /api/public/center} 的形状是前端列表 + 分页条的唯一来源：
     * {@code data.items} 数组、{@code total/page/size/pages} 四个分页字段，
     * 外加<b>全站口径</b>的 {@code stats}。少一个字段前端就渲染不出分页条。
     */
    @Test
    @DisplayName("★ center：分页字段 + stats 一起下发，page/size/category/sort 原样传给服务层")
    void centerCarriesPagingFields() throws Exception {
        RecordingSites sites = new RecordingSites();

        mvc(new FakeAuth(null), sites)
                .perform(get("/api/public/center")
                        .param("page", "2")
                        .param("size", "5")
                        .param("category", "数字艺术")
                        .param("sort", "visits"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andExpect(jsonPath("$.data.items.length()").value(1))
                .andExpect(jsonPath("$.data.items[0].slug").value("senye"))
                .andExpect(jsonPath("$.data.total").value(1))
                .andExpect(jsonPath("$.data.page").value(2))
                .andExpect(jsonPath("$.data.size").value(5))
                .andExpect(jsonPath("$.data.pages").value(1))
                .andExpect(jsonPath("$.data.stats.publicSites").value(1))
                .andExpect(jsonPath("$.data.stats.runsToday").value(1));

        assertThat(sites.centerQuery.page()).isEqualTo(2);
        assertThat(sites.centerQuery.size()).isEqualTo(5);
        assertThat(sites.centerCategory).isEqualTo("数字艺术");
        assertThat(sites.centerSort).isEqualTo("visits");
    }

    @Test
    @DisplayName("★ center：size 越界被夹到 100、page 不传默认 0（越界参数不进服务层）")
    void centerClampsIncomingParams() throws Exception {
        RecordingSites sites = new RecordingSites();

        mvc(new FakeAuth(null), sites)
                .perform(get("/api/public/center").param("size", "999"))
                .andExpect(status().isOk());

        assertThat(sites.centerQuery.size()).isEqualTo(PageQuery.MAX_SIZE);
        assertThat(sites.centerQuery.page()).isZero();
    }

    /**
     * {@code GET /api/public/categories}：<b>免登录</b>、{@code string[]}。
     *
     * <p>这里只钉接线（控制器 → 服务层 → 信封），"清单里到底有哪些分类"
     * 由 {@code CenterPagingTest} 打真实库验证。
     */
    @Test
    @DisplayName("★ categories：匿名返回 string[]，空清单也是数组")
    void categoriesArePlainStringArray() throws Exception {
        RecordingSites sites = new RecordingSites();

        mvc(new FakeAuth(null), sites)
                .perform(get("/api/public/categories"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andExpect(jsonPath("$.data.length()").value(2))
                .andExpect(jsonPath("$.data[0]").value("咖啡与食物"))
                .andExpect(jsonPath("$.data[1]").value("数字艺术"));
    }

    private static MockMvc mvc(AuthService auth, SiteService sites) {
        return MockMvcBuilders
                .standaloneSetup(new PublicSiteController(sites, auth)).build();
    }

    private static User user(String id) {
        User user = new User();
        user.setId(id);
        user.setEmail("lin@loom.local");
        user.setNickname("林知夏");
        return user;
    }

    // ------------------------------------------------------------ 假实现

    /** 只回答"当前登录用户是谁"；{@code null} 表示匿名 */
    private static class FakeAuth extends AuthService {
        private final User user;

        FakeAuth(User user) {
            super(null, null, null, null);
            this.user = user;
        }

        @Override
        public Optional<User> current() {
            return Optional.ofNullable(user);
        }
    }

    /** 记录"谁访问了哪个 slug"，并给网站中心 / 分类提供固定数据；不做任何真实计数 */
    private static final class RecordingSites extends SiteService {
        private final List<String> calls = new ArrayList<>();
        private PageQuery centerQuery;
        private String centerCategory;
        private String centerSort;

        RecordingSites() {
            super(null, null, null, null, null, null, null, null, null);
        }

        @Override
        public void registerVisitBySlug(String slug, String visitorId) {
            calls.add(slug + "<-" + visitorId);
        }

        @Override
        public List<String> publicCategories() {
            return List.of("咖啡与食物", "数字艺术");
        }

        @Override
        public SiteDtos.CenterResponse center(PageQuery query, String category, String sort) {
            centerQuery = query;
            centerCategory = category;
            centerSort = sort;
            PageResult<SiteDtos.PublicSiteView> page = query.result(
                    List.of(new SiteDtos.PublicSiteView("site_1", "森野花房", "senye",
                            "一间安静的小店", "描述", "数字艺术", "/s/senye/", 7,
                            "2026-12-05T04:00:00Z", "林知夏")),
                    1L);
            return SiteDtos.CenterResponse.of(page, new SiteDtos.CenterStats(1, 1));
        }
    }
}
