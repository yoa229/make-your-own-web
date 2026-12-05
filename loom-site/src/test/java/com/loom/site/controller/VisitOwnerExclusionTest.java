package com.loom.site.controller;

import com.loom.agent.service.CatalogService;
import com.loom.agent.service.SessionService;
import com.loom.common.config.LoomProperties;
import com.loom.common.settings.SettingsService;
import com.loom.common.workspace.WorkspaceStore;
import com.loom.deploy.repository.DeploymentMapper;
import com.loom.deploy.service.ArtifactVerifier;
import com.loom.deploy.service.DeployService;
import com.loom.site.SiteTestApplication;
import com.loom.site.dto.SiteDtos;
import com.loom.site.model.Site;
import com.loom.site.model.SiteStatus;
import com.loom.site.repository.SiteMapper;
import com.loom.site.service.CategoryService;
import com.loom.site.service.SiteService;
import com.loom.site.service.SiteVersionService;
import com.loom.user.model.Role;
import com.loom.user.model.User;
import com.loom.user.service.AuthService;
import com.loom.user.service.UserService;
import jakarta.servlet.http.HttpSession;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.context.HttpSessionSecurityContextRepository;
import org.springframework.security.web.context.SecurityContextHolderFilter;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 「访问量不数站点主人自己」的<b>真实链路</b>验证。
 *
 * <h3>这条用例要回答的问题</h3>
 * {@code POST /api/public/visit} 挂在 {@code /api/public/**} 上，是 {@code permitAll}。
 * 一个<b>不要求认证</b>的接口，还能不能认出"来的是不是站点主人"？
 *
 * <h3>答案</h3> 能。Spring Security 的 {@code SecurityContextHolderFilter} 对<b>每一条</b>
 * 经过过滤器链的请求都会用 {@code HttpSessionSecurityContextRepository} 从 session 里
 * 恢复 SecurityContext —— 授权规则（{@code permitAll} / {@code authenticated}）只管
 * "要不要拦"，不影响"能不能看见"。所以这里用<b>真实组件</b>复现生产链路：
 * <ol>
 *   <li>真实的 {@link HttpSessionSecurityContextRepository}（与
 *       {@code SecurityConfig#securityContextRepository()} 同一个类）；</li>
 *   <li>真实的 {@link SecurityContextHolderFilter}（生产由
 *       {@code .securityContext(...)} 注册进过滤器链）；</li>
 *   <li>真实的 {@link MockHttpSession}，里面放的就是登录时写进 session 的那份
 *       {@link HttpSessionSecurityContextRepository#SPRING_SECURITY_CONTEXT_KEY}；</li>
 *   <li>真实的 {@link AuthService}（{@code current()} 按 principal 里的邮箱查库）；</li>
 *   <li>真实的 {@link SiteService} + 真实 MySQL（{@code loom_test}）计数。</li>
 * </ol>
 * 结果是库里的 {@code visits} 变没变 —— 这是唯一有意义的断言。
 *
 * <p>生产链路的端到端证据还有一条：验收脚本用真实 Cookie（JSESSIONID）请求
 * {@code /api/public/visit}，主人的 {@code visits} 不动、匿名请求 +1。
 */
@SpringBootTest(classes = SiteTestApplication.class)
@Transactional
class VisitOwnerExclusionTest {

    private static final String OWNER_EMAIL = "owner-visit@loom.local";
    private static final String OTHER_EMAIL = "reader-visit@loom.local";

    @TempDir
    Path dataDir;

    @Autowired
    private SiteMapper siteMapper;

    @Autowired
    private DeploymentMapper deploymentMapper;

    @Autowired
    private SessionService sessions;

    @Autowired
    private CatalogService catalog;

    @Autowired
    private CategoryService categories;

    @Autowired
    private UserService users;

    @Autowired
    private AuthService realAuthService;

    @Autowired
    private LoomProperties configured;

    /** 可调业务参数（发布上限等）来自真实设置表 */
    @Autowired
    private SettingsService settings;

    @Autowired
    private TransactionTemplate transactionTemplate;

    private LoomProperties props;
    private WorkspaceStore workspace;
    private SiteService sites;
    private MockMvc mvc;

    private User owner;
    private User other;
    private Site site;

    @BeforeEach
    void setUp() throws Exception {
        props = new LoomProperties(
                dataDir.toString(), configured.secretKey(), configured.gitExe());
        workspace = new WorkspaceStore(props);
        sites = new SiteService(siteMapper, workspace,
                new SiteVersionService(workspace, props),
                new DeployService(workspace, deploymentMapper, new ArtifactVerifier(), settings),
                sessions, catalog, users, categories, transactionTemplate);

        owner = users.create(OWNER_EMAIL, "loom123456", "站长本人", Role.USER, 2);
        other = users.create(OTHER_EMAIL, "loom123456", "路人", Role.USER, 2);
        site = publishedSite();

        HttpSessionSecurityContextRepository repository = new HttpSessionSecurityContextRepository();
        mvc = MockMvcBuilders
                .standaloneSetup(new PublicSiteController(sites, realAuthService))
                // 生产由 .securityContext(repo) 注册进过滤器链，这里用同一个真实组件
                .addFilters(new SecurityContextHolderFilter(repository))
                .build();
    }

    @Test
    @DisplayName("★ 主人带着登录态访问自己的站点：visits 不变（真实 SecurityContext 从 session 恢复）")
    void ownerVisitIsNotCounted() throws Exception {
        long before = visits();

        visit(loggedIn(owner));

        assertThat(visits()).isEqualTo(before);
    }

    @Test
    @DisplayName("★ 别的登录用户访问：visits +1（只排除主人，不排除所有登录用户）")
    void otherUsersVisitIsCounted() throws Exception {
        long before = visits();

        visit(loggedIn(other));

        assertThat(visits()).isEqualTo(before + 1);
    }

    @Test
    @DisplayName("★ 匿名访问（mirror 子请求没带 Cookie）：visits +1")
    void anonymousVisitIsCounted() throws Exception {
        long before = visits();

        visit(post("/api/public/visit").header(PublicSiteController.VISIT_PATH_HEADER, pathOf()));

        assertThat(visits()).isEqualTo(before + 1);
    }

    @Test
    @DisplayName("★ 主人访问 index.html 形态的首页同样不计数；子资源任何人不计数")
    void ownerIndexHtmlIsNotCountedEither() throws Exception {
        long before = visits();

        visit(loggedIn(owner, "/s/" + site.getSlug() + "/index.html"));
        visit(loggedIn(owner, "/s/" + site.getSlug() + "/app.js"));

        assertThat(visits()).isEqualTo(before);
    }

    // ------------------------------------------------------------ 造数据

    private Site publishedSite() throws Exception {
        Site created = siteMapper.selectById(sites.create(owner, new SiteDtos.CreateSiteRequest(
                "访问量实验站", "一间安静的小店", "生活方式", "dsh", "deepseek-flash", "PRIVATE"
        )).site().id());
        Files.createDirectories(workspace.publicDir(created.getId()));
        Files.writeString(workspace.publicDir(created.getId()).resolve("index.html"),
                "<!doctype html><html><body>visit</body></html>");
        created.setStatus(SiteStatus.READY);
        siteMapper.updateById(created);
        sites.publish(owner.getId(), created.getId());
        return siteMapper.selectById(created.getId());
    }

    /** 造一个"登录过"的 session：内容与 {@code AuthService#saveContext} 写进去的那份同形 */
    private MockHttpSession sessionFor(User user) {
        Authentication authentication = new UsernamePasswordAuthenticationToken(
                new org.springframework.security.core.userdetails.User(
                        user.getEmail(), "{noop}!", true, true, true, true,
                        List.of(new SimpleGrantedAuthority("ROLE_" + user.getRole().name()))),
                null,
                List.of(new SimpleGrantedAuthority("ROLE_" + user.getRole().name())));
        SecurityContext context = SecurityContextHolder.createEmptyContext();
        context.setAuthentication(authentication);

        MockHttpSession session = new MockHttpSession();
        session.setAttribute(
                HttpSessionSecurityContextRepository.SPRING_SECURITY_CONTEXT_KEY, context);
        return session;
    }

    private MockHttpServletRequestBuilder loggedIn(User user) {
        return loggedIn(user, pathOf());
    }

    private MockHttpServletRequestBuilder loggedIn(User user, String path) {
        return post("/api/public/visit")
                .session(sessionFor(user))
                .header(PublicSiteController.VISIT_PATH_HEADER, path);
    }

    private String pathOf() {
        return "/s/" + site.getSlug() + "/";
    }

    private void visit(MockHttpServletRequestBuilder request) throws Exception {
        mvc.perform(request).andExpect(status().isOk());
    }

    private long visits() {
        return siteMapper.selectById(site.getId()).getVisits();
    }
}
