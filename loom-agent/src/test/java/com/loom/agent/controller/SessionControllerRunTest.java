package com.loom.agent.controller;

import com.loom.agent.AgentTestApplication;
import com.loom.agent.adapter.AgentAdapterRegistry;
import com.loom.agent.model.ChatSession;
import com.loom.agent.model.ToolEvent;
import com.loom.agent.service.AttachmentService;
import com.loom.agent.service.CatalogService;
import com.loom.agent.service.ModelUsageService;
import com.loom.agent.service.RunRegistry;
import com.loom.agent.service.RunService;
import com.loom.agent.service.SessionService;
import com.loom.common.api.BizException;
import com.loom.common.api.ErrorCode;
import com.loom.common.api.GlobalExceptionHandler;
import com.loom.common.settings.SettingsService;
import com.loom.common.workspace.WorkspaceStore;
import com.loom.user.model.User;
import com.loom.user.service.AuthService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.annotation.Transactional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;
import static org.hamcrest.Matchers.nullValue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 「运行快照」两个接口的契约测试：{@code GET /api/sessions/{id}/run} 与
 * {@code POST /api/sessions/{id}/run/cancel}。
 *
 * <p>它们解决的是一个真实的体验问题：一次 harness 运行要 60-120 秒，而 SSE 流归页面组件
 * 所有 —— 用户切到别的页面，流就断了，服务端的运行却还在继续。没有这两个接口，他回来后
 * 只能看到一个空对话 + 一句「上一轮还在运行」，既不知道跑了多久、也不知道在做什么、
 * 更没法停。
 *
 * <p>真实 Spring 上下文 + 真 MySQL（{@code loom_test}）+ 真实 {@link SessionService}：
 * "别人的会话 → 404"与"会话不存在 → 404"必须由<b>同一段归属校验</b>保证，
 * 假实现验证不了这一点。{@link RunRegistry} 每个用例一套，不污染上下文里的单例。
 */
@SpringBootTest(classes = AgentTestApplication.class)
@Transactional
class SessionControllerRunTest {

    private static final String OWNER = "u_run_owner";
    private static final String OTHER = "u_run_other";

    @Autowired
    private SessionService sessions;

    @Autowired
    private CatalogService catalog;

    private RunRegistry registry;
    private RunService runs;
    private MockMvc mvc;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        registry = new RunRegistry();
        runs = new RunService(
                sessions,
                catalog,
                mock(AgentAdapterRegistry.class),
                registry,
                mock(WorkspaceStore.class),
                mock(org.springframework.beans.factory.ObjectProvider.class),
                mock(ModelUsageService.class),
                mock(SettingsService.class));

        AuthService auth = mock(AuthService.class);
        when(auth.requireCurrent()).thenReturn(user(OWNER));
        mvc = MockMvcBuilders
                .standaloneSetup(new SessionController(auth, sessions, runs,
                        mock(AttachmentService.class)))
                .setControllerAdvice(new GlobalExceptionHandler())
                .build();
    }

    private static User user(String id) {
        User user = new User();
        user.setId(id);
        user.setEmail(id + "@loom.local");
        user.setNickname("测试用户");
        return user;
    }

    private ChatSession newSession(String ownerId) {
        return sessions.create("site_run", ownerId, "第一版", "dsh", "deepseek-flash", "");
    }

    // ------------------------------------------------------------ GET run

    @Test
    @DisplayName("★ 运行中：phase / 已累积的正文、思考、工具 / 已跑秒数都拿得到")
    void runningRunReturnsLiveSnapshot() throws Exception {
        ChatSession session = newSession(OWNER);
        RunRegistry.ActiveRun run = registry.register(session.getId());
        run.phase("harness 正在处理 styles.css");
        run.appendText("好的，我先搭一个框架。");
        run.appendThinking("先看现有文件");
        run.addTool(new ToolEvent("e_1", ToolEvent.KIND_WRITE, "harness 写入文件",
                "index.html · 812 字节", "done", 180));

        mvc.perform(get("/api/sessions/{id}/run", session.getId()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andExpect(jsonPath("$.data.running").value(true))
                .andExpect(jsonPath("$.data.phase").value("harness 正在处理 styles.css"))
                .andExpect(jsonPath("$.data.text").value("好的，我先搭一个框架。"))
                .andExpect(jsonPath("$.data.thinking").value("先看现有文件"))
                .andExpect(jsonPath("$.data.tools.length()").value(1))
                .andExpect(jsonPath("$.data.tools[0].id").value("e_1"))
                .andExpect(jsonPath("$.data.tools[0].kind").value("write"))
                .andExpect(jsonPath("$.data.tools[0].detail").value("index.html · 812 字节"))
                .andExpect(jsonPath("$.data.tools[0].duration").value(180))
                // 还在跑：没有失败原因，但开始时间是有的（前端据此显示"已 N 秒"）
                .andExpect(jsonPath("$.data.error").value(nullValue()))
                .andExpect(jsonPath("$.data.startedAt").isNotEmpty());
    }

    @Test
    @DisplayName("★ 已结束：running=false，但最终正文还在（页面据此重新拉会话）")
    void finishedRunReturnsFinalSnapshot() throws Exception {
        ChatSession session = newSession(OWNER);
        RunRegistry.ActiveRun run = registry.register(session.getId());
        run.phase("harness 正在处理 index.html");
        run.appendText("改好了，一共写了 2 个文件。");
        registry.remove(session.getId());

        mvc.perform(get("/api/sessions/{id}/run", session.getId()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andExpect(jsonPath("$.data.running").value(false))
                .andExpect(jsonPath("$.data.text").value("改好了，一共写了 2 个文件。"))
                .andExpect(jsonPath("$.data.phase").value("harness 正在处理 index.html"))
                .andExpect(jsonPath("$.data.startedAt").isNotEmpty())
                .andExpect(jsonPath("$.data.error").value(nullValue()));
    }

    @Test
    @DisplayName("★ 从没跑过：200 + running=false（不是 404，前端少一个分支）")
    void neverRanReturnsIdleState() throws Exception {
        ChatSession session = newSession(OWNER);

        mvc.perform(get("/api/sessions/{id}/run", session.getId()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andExpect(jsonPath("$.data.running").value(false))
                .andExpect(jsonPath("$.data.elapsedSeconds").value(0))
                .andExpect(jsonPath("$.data.startedAt").value(nullValue()))
                .andExpect(jsonPath("$.data.phase").value(nullValue()))
                .andExpect(jsonPath("$.data.text").value(""))
                .andExpect(jsonPath("$.data.thinking").value(""))
                .andExpect(jsonPath("$.data.tools.length()").value(0))
                .andExpect(jsonPath("$.data.error").value(nullValue()));
    }

    @Test
    @DisplayName("★ 别人的会话 → 404（与「不存在」同一个口径，不泄漏存在性）")
    void otherOwnersSessionLooksMissing() throws Exception {
        ChatSession others = newSession(OTHER);

        mvc.perform(get("/api/sessions/{id}/run", others.getId()))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value(ErrorCode.SESSION_NOT_FOUND.code()));

        // 取消同理：不能因为"猜到了别人的会话 id"就停掉他的运行
        mvc.perform(post("/api/sessions/{id}/run/cancel", others.getId()))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value(ErrorCode.SESSION_NOT_FOUND.code()));
    }

    @Test
    @DisplayName("不存在的会话 → 404")
    void unknownSessionIs404() throws Exception {
        mvc.perform(get("/api/sessions/{id}/run", "ses_does_not_exist"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value(ErrorCode.SESSION_NOT_FOUND.code()));
    }

    // ------------------------------------------------------------ POST run/cancel

    @Test
    @DisplayName("★ 停止：200 {ok:true, message:已请求停止}，运行被标记取消")
    void cancelRequestsStop() throws Exception {
        ChatSession session = newSession(OWNER);
        RunRegistry.ActiveRun run = registry.register(session.getId());

        mvc.perform(post("/api/sessions/{id}/run/cancel", session.getId()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andExpect(jsonPath("$.data.ok").value(true))
                .andExpect(jsonPath("$.data.message").value("已请求停止"));

        // 真正的"停下来"由适配器的看门狗完成：这里能断言的是取消信号已经送达
        assertThat(run.isCancelled()).isTrue();
    }

    @Test
    @DisplayName("★ 没在跑 → 409「当前没有正在运行的任务」")
    void cancelWithoutRunConflicts() throws Exception {
        ChatSession session = newSession(OWNER);

        mvc.perform(post("/api/sessions/{id}/run/cancel", session.getId()))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value(ErrorCode.RUN_NOT_ACTIVE.code()))
                .andExpect(jsonPath("$.message").value("当前没有正在运行的任务"));

        // 已经跑完（只剩结束快照）同样不算"在跑"，否则界面会一直显示一个假的进度条
        registry.register(session.getId());
        registry.remove(session.getId());
        mvc.perform(post("/api/sessions/{id}/run/cancel", session.getId()))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value(ErrorCode.RUN_NOT_ACTIVE.code()));
    }

    // ------------------------------------------------------------ 40004 的文案

    @Test
    @DisplayName("★ 40004 自带上下文：已 N 秒 + 当前阶段 + 该点哪里停")
    void alreadyActiveMessageCarriesContext() throws Exception {
        ChatSession session = newSession(OWNER);
        // 会话状态 = RUNNING（库里），注册表里也有对应的现场
        sessions.beginRun(OWNER, session.getId(), "做一个花房网站");
        RunRegistry.ActiveRun run = registry.register(session.getId());
        run.phase("harness 正在处理 styles.css");
        Thread.sleep(1_100);

        BizException e = catchThrowableOfType(
                () -> runs.run(user(OWNER), session.getId(), "再改一下首页"),
                BizException.class);

        assertThat(e).isNotNull();
        assertThat(e.errorCode()).isEqualTo(ErrorCode.RUN_ALREADY_ACTIVE);
        // 光说"还在运行，请等它结束"等于让用户干等：必须能自解释
        assertThat(e.getMessage())
                .containsPattern("已 \\d+ 秒")
                .contains("harness 正在处理 styles.css")
                .contains("停止");
    }
}
