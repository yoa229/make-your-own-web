package com.loom.site.controller;

import com.loom.agent.model.ChatSession;
import com.loom.agent.model.RunStatus;
import com.loom.agent.repository.SessionMapper;
import com.loom.agent.service.RunRegistry;
import com.loom.agent.service.SessionService;
import com.loom.common.api.ErrorCode;
import com.loom.common.api.GlobalExceptionHandler;
import com.loom.common.util.IdGen;
import com.loom.common.util.Timestamps;
import com.loom.site.SiteTestApplication;
import com.loom.site.model.Site;
import com.loom.site.model.SiteStatus;
import com.loom.site.repository.SiteMapper;
import com.loom.site.service.SitePreviewService;
import com.loom.site.service.SiteService;
import com.loom.site.service.SiteSessionService;
import com.loom.user.model.User;
import com.loom.user.service.AuthService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.greaterThanOrEqualTo;
import static org.hamcrest.Matchers.nullValue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * <b>一个站点多个会话</b>的三个接口：
 * {@code POST /api/sites/{id}/sessions}、{@code GET /api/sites/{id}/sessions}、
 * {@code GET /api/sites/{id}/run}。
 *
 * <p>钉住的事实：
 * <ul>
 *   <li>站点作者能开会话；<b>别人 403</b>（明确告诉他越权了）；站点已删除 404；</li>
 *   <li>不传标题时按"这个站点第几个会话"自动起名（主会话是第 1 个 → 「第 2 次改动」）；</li>
 *   <li>新建会话<b>继承主会话</b>的引擎 / 模型，并且<b>不改</b>
 *       {@code sites.main_session_id}；</li>
 *   <li>列表按 {@code updated_at} 倒序，带 {@code running} / {@code main} /
 *       {@code messageCount} / {@code contextUsed}；</li>
 *   <li>站点运行状态能说出"在哪个会话里、跑了多久、在做什么"。</li>
 * </ul>
 *
 * <p>真实 Spring 上下文 + 真 MySQL（{@code loom_test}）+ 真 {@link SiteSessionService}。
 * {@code @Transactional} 让每个用例结束时回滚，所以 {@code loom_test} 里不会留下数据；
 * 只有 {@link RunRegistry}（进程内单例）不跟着回滚，需要在 {@link #cleanUp()} 里手工清。
 */
@SpringBootTest(classes = SiteTestApplication.class)
@Transactional
class SiteSessionsControllerTest {

    private static final String OWNER = "u_sess_owner";
    private static final String OTHER = "u_sess_other";

    @Autowired
    private SiteMapper siteMapper;

    @Autowired
    private SessionMapper sessionMapper;

    @Autowired
    private SessionService sessions;

    @Autowired
    private SiteService sites;

    @Autowired
    private SiteSessionService siteSessions;

    /** 上下文里的那个单例（进程级），用例用完要自己清干净 */
    @Autowired
    private RunRegistry runs;

    private AuthService auth;
    private MockMvc mvc;
    private Site site;

    /** 本用例在注册表里占过的会话（{@link #cleanUp()} 逐个撤销） */
    private final List<String> registered = new ArrayList<>();

    @BeforeEach
    void setUp() {
        auth = mock(AuthService.class);
        when(auth.requireCurrent()).thenReturn(user(OWNER));
        mvc = MockMvcBuilders
                .standaloneSetup(new SiteController(auth, sites, siteSessions,
                        mock(SitePreviewService.class)))
                .setControllerAdvice(new GlobalExceptionHandler())
                .build();
        site = newSite(OWNER, "多会话站点");
    }

    @AfterEach
    void cleanUp() {
        // 运行登记表是进程内单例，不跟着事务回滚 —— 不清会让下一个用例看到别人的"正在运行"
        for (String sessionId : registered) {
            runs.cancel(sessionId);
            runs.remove(sessionId);
            runs.releaseSite(site.getId(), sessionId);
        }
        registered.clear();
    }

    // ------------------------------------------------------------ POST 新建会话

    @Test
    @DisplayName("★ 作者可以给已有站点开新会话：不传标题时自动起名，引擎/模型继承主会话")
    void ownerCanCreateAnotherSession() throws Exception {
        ChatSession main = mainSession();

        mvc.perform(post("/api/sites/{id}/sessions", site.getId())
                        .contentType("application/json")
                        .content("{}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andExpect(jsonPath("$.data.id").isNotEmpty())
                .andExpect(jsonPath("$.data.siteId").value(site.getId()))
                // 主会话是「第 1 次」，所以第一个新建的是「第 2 次改动」
                .andExpect(jsonPath("$.data.title").value("第 2 次改动"))
                .andExpect(jsonPath("$.data.agentId").value(main.getAgentId()))
                .andExpect(jsonPath("$.data.modelId").value(main.getModelId()))
                .andExpect(jsonPath("$.data.status").value(RunStatus.IDLE.name()))
                // 新会话是空的：第一句话该由用户说
                .andExpect(jsonPath("$.data.messages.length()").value(0));

        // 主会话语义不变：新建会话不篡改 sites.main_session_id
        assertThat(siteMapper.selectById(site.getId()).getMainSessionId()).isEqualTo(main.getId());
        assertThat(sessions.findBySiteNewestFirst(site.getId())).hasSize(2);
    }

    @Test
    @DisplayName("body 可以整个不带；也接受调用方自己起的标题（首尾空白会被去掉）")
    void acceptsExplicitTitleAndEmptyBody() throws Exception {
        mainSession();

        mvc.perform(post("/api/sites/{id}/sessions", site.getId()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.title").value("第 2 次改动"));

        mvc.perform(post("/api/sites/{id}/sessions", site.getId())
                        .contentType("application/json")
                        .content("{\"title\":\"  换个配色  \"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.title").value("换个配色"));
    }

    @Test
    @DisplayName("★ 别人的站点 → 403（明确越权，不是让人以为 id 打错了的 404）")
    void anotherOwnerGets403() throws Exception {
        mainSession();
        when(auth.requireCurrent()).thenReturn(user(OTHER));

        mvc.perform(post("/api/sites/{id}/sessions", site.getId())
                        .contentType("application/json")
                        .content("{}"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value(ErrorCode.FORBIDDEN.code()));

        mvc.perform(get("/api/sites/{id}/sessions", site.getId()))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value(ErrorCode.FORBIDDEN.code()));

        mvc.perform(get("/api/sites/{id}/run", site.getId()))
                .andExpect(status().isForbidden());
    }

    @Test
    @DisplayName("★ 站点已删除 → 404（是不是你的已经没有意义了）")
    void deletedSiteIs404() throws Exception {
        mainSession();
        site.setDeletedAt(Timestamps.now());
        site.setStatus(SiteStatus.DELETED);
        siteMapper.updateById(site);

        mvc.perform(post("/api/sites/{id}/sessions", site.getId())
                        .contentType("application/json")
                        .content("{}"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value(ErrorCode.SITE_NOT_FOUND.code()));

        mvc.perform(get("/api/sites/{id}/sessions", site.getId()))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value(ErrorCode.SITE_NOT_FOUND.code()));
    }

    // ------------------------------------------------------------ GET 列表

    @Test
    @DisplayName("★ 列表：updated_at 倒序 + 主会话标记 + 消息条数 + 上下文占用")
    void listsSessionsNewestFirstWithFlags() throws Exception {
        ChatSession main = mainSession();
        ChatSession second = newSession("第 2 次改动");
        ChatSession third = newSession("第 3 次改动");

        sessions.appendMessage(second.getId(), "user", "把首页改亮一点", List.of());
        sessions.appendMessage(second.getId(), "assistant", "好了。", List.of());
        // 注意顺序：recordContextUsed 会把 updated_at 刷成"现在"，所以时间要在它之后再压
        sessions.recordContextUsed(second.getId(), 28_965);

        // 显式写更新时间：三次 create 挨得太近，不写就可能拿到同一个时刻
        touch(main, Instant.parse("2026-01-01T00:00:00Z"));
        touch(second, Instant.parse("2026-01-02T00:00:00Z"));
        touch(third, Instant.parse("2026-01-03T00:00:00Z"));

        mvc.perform(get("/api/sites/{id}/sessions", site.getId()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andExpect(jsonPath("$.data.length()").value(3))
                // 最近动过的排最前
                .andExpect(jsonPath("$.data[0].id").value(third.getId()))
                .andExpect(jsonPath("$.data[1].id").value(second.getId()))
                .andExpect(jsonPath("$.data[2].id").value(main.getId()))
                // 主会话标记：只有 main_session_id 那一条
                .andExpect(jsonPath("$.data[2].main").value(true))
                .andExpect(jsonPath("$.data[1].main").value(false))
                // 消息条数是真数出来的
                .andExpect(jsonPath("$.data[1].messageCount").value(2))
                .andExpect(jsonPath("$.data[0].messageCount").value(0))
                // 上下文占用照原样返回（不是 0、也不是百分比）
                .andExpect(jsonPath("$.data[1].contextUsed").value(28_965))
                // 没在跑
                .andExpect(jsonPath("$.data[0].running").value(false));
    }

    @Test
    @DisplayName("★ 列表里的 running：正在跑的那个会话标 true，同站点其它会话仍是 false")
    void runningFlagFollowsTheRegistry() throws Exception {
        ChatSession main = mainSession();
        ChatSession second = newSession("第 2 次改动");

        // 模拟"第二个会话正在跑"：站点锁 + 会话登记都在
        runs.acquireSite(site.getId(), second.getId());
        runs.register(second.getId()).phase("harness 正在写 index.html");
        registered.add(second.getId());

        mvc.perform(get("/api/sites/{id}/sessions", site.getId()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.length()").value(2))
                .andExpect(jsonPath("$.data[0].id").value(second.getId()))
                .andExpect(jsonPath("$.data[0].running").value(true))
                .andExpect(jsonPath("$.data[1].id").value(main.getId()))
                .andExpect(jsonPath("$.data[1].running").value(false));
    }

    // ------------------------------------------------------------ GET 站点运行状态

    @Test
    @DisplayName("★ 站点没在跑：200 + running=false（不是 404）")
    void idleSiteRunState() throws Exception {
        mainSession();

        mvc.perform(get("/api/sites/{id}/run", site.getId()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andExpect(jsonPath("$.data.running").value(false))
                .andExpect(jsonPath("$.data.sessionId").value(nullValue()))
                .andExpect(jsonPath("$.data.sessionTitle").value(nullValue()))
                .andExpect(jsonPath("$.data.elapsedSeconds").value(0))
                .andExpect(jsonPath("$.data.phase").value(nullValue()));
    }

    @Test
    @DisplayName("★ 站点正在跑：说出是哪个会话、跑了多久、卡在哪一步")
    void busySiteRunStateCarriesTheSessionAndSeconds() throws Exception {
        mainSession();
        ChatSession second = newSession("第 2 次改动");

        runs.acquireSite(site.getId(), second.getId());
        runs.register(second.getId()).phase("harness 正在写 index.html");
        registered.add(second.getId());
        Thread.sleep(1_100);

        mvc.perform(get("/api/sites/{id}/run", site.getId()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.running").value(true))
                .andExpect(jsonPath("$.data.sessionId").value(second.getId()))
                // 标题要下发给前端：用户据此知道该切到哪个会话去停止
                .andExpect(jsonPath("$.data.sessionTitle").value("第 2 次改动"))
                .andExpect(jsonPath("$.data.phase").value("harness 正在写 index.html"))
                .andExpect(jsonPath("$.data.startedAt").isNotEmpty())
                .andExpect(jsonPath("$.data.elapsedSeconds").value(greaterThanOrEqualTo(1)));
    }

    // ------------------------------------------------------------ 辅助

    private static User user(String id) {
        User user = new User();
        user.setId(id);
        user.setEmail(id + "@loom.local");
        user.setNickname(id);
        user.setSiteLimit(10);
        return user;
    }

    /** 直接落一行站点：这里测的是"站点下的会话"，不需要建工作区 / Git */
    private Site newSite(String ownerId, String name) {
        Site created = new Site();
        created.setId(IdGen.of("site"));
        created.setOwnerId(ownerId);
        created.setName(name);
        created.setSlug(created.getId().replace('_', '-'));
        created.setDescription("测试站点");
        created.setCategory("生活方式");
        created.setStatus(SiteStatus.DRAFT);
        siteMapper.insert(created);
        return created;
    }

    /** 站点的主会话（真实建站流程会建它，并写进 sites.main_session_id） */
    private ChatSession mainSession() {
        ChatSession main = newSession("第一版");
        site.setMainSessionId(main.getId());
        site.setUpdatedAt(Timestamps.now());
        siteMapper.updateById(site);
        return main;
    }

    private ChatSession newSession(String title) {
        return sessions.create(site.getId(), site.getOwnerId(), title, "dsh", "deepseek-flash", "");
    }

    /** 改一行会话的 {@code updated_at}（{@code create} 落的是"现在"，三次挤在同一毫秒里） */
    private void touch(ChatSession session, Instant updatedAt) {
        ChatSession row = sessions.requireById(session.getId());
        row.setUpdatedAt(updatedAt);
        sessionMapper.updateById(row);
    }
}
