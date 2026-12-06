package com.loom.agent.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.loom.agent.AgentTestApplication;
import com.loom.agent.adapter.AgentAdapter;
import com.loom.agent.adapter.AgentAdapterRegistry;
import com.loom.agent.adapter.EventSink;
import com.loom.agent.adapter.RunContext;
import com.loom.agent.model.AgentDef;
import com.loom.agent.model.ChatMessage;
import com.loom.agent.model.ChatSession;
import com.loom.agent.model.ModelDef;
import com.loom.agent.model.RunStatus;
import com.loom.agent.repository.MessageMapper;
import com.loom.agent.repository.SessionMapper;
import com.loom.common.api.BizException;
import com.loom.common.api.ErrorCode;
import com.loom.common.port.SiteRunHook;
import com.loom.common.settings.SettingsService;
import com.loom.common.workspace.WorkspaceStore;
import com.loom.user.model.User;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.catchThrowableOfType;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * <b>站点级运行锁</b>：一个站点可以有多个会话，它们共用同一个工作目录
 * （{@code workspaces/{siteId}/public/} 与那份 {@code .git}），所以同一站点同一时刻
 * 只允许一个会话在跑 —— 否则两个 harness 会互相覆盖页面、抢同一个 Git 索引。
 *
 * <p>钉住四件事：
 * <ol>
 *   <li>会话 A 在跑时，同一站点的会话 B 发起 → <b>409 {@code SITE_BUSY}</b>，
 *       消息里带占位会话的标题与已跑秒数（用户要知道该切到哪儿去停）；</li>
 *   <li><b>四种终态都要归还站点锁</b>：成功 / 失败 / 取消 / <b>超时</b>。
 *       漏一种，这个站点就永久卡在"另一个会话正在运行" —— 界面上没有任何人能解开它，
 *       所以每种终态之后都要再发起一次，能起来才算数；</li>
 *   <li>不同站点<b>互不互斥</b>：锁是按站点的；</li>
 *   <li>会话级口径不变：<b>自己</b>上一轮还在跑时仍然是 40004。</li>
 * </ol>
 *
 * <h3>为什么这个类不用 {@code @Transactional}</h3>
 * 和 {@code RunServiceUsageTest} 同一个原因：运行跑在虚拟线程上，测试事务里的数据
 * 只有测试线程看得见。所以这里手工收拾现场 —— 只往 {@code sessions} / {@code messages}
 * 写数据，结束后按 id 删干净，目录（engines / models）用 mock 顶掉，
 * 于是 {@code loom_test} 跑完仍然是空的。
 */
@SpringBootTest(classes = AgentTestApplication.class)
class RunServiceSiteLockTest {

    private static final String SITE = "site_lock_a";
    private static final String OTHER_SITE = "site_lock_b";
    private static final String OWNER = "u_lock_owner";

    @Autowired
    private SessionMapper sessionMapper;

    @Autowired
    private MessageMapper messageMapper;

    private RunRegistry registry;
    private CatalogService catalog;
    private SessionService sessions;
    private RunService runs;

    private final List<ChatSession> created = new ArrayList<>();

    @BeforeEach
    void setUp() {
        catalog = mock(CatalogService.class);
        when(catalog.requireAgent("dsh")).thenReturn(agent());
        when(catalog.requireModel("deepseek-flash")).thenReturn(model());
        sessions = new SessionService(sessionMapper, messageMapper, catalog, attachmentService());
    }

    /**
     * 附件服务替身：这些用例跑的都是<b>纯文字</b>的一轮，附件那一段不该参与。
     *
     * <p>stub 掉 {@code requireBindable} 是为了让"一次都没带图"这条路真的什么都不做 ——
     * 没人 stub 时 Mockito 返回 {@code null}，虽然下游都挡得住 null，
     * 但那属于"碰巧没炸"，不是我们要断言的契约。
     */
    private AttachmentService attachmentService() {
        AttachmentService attachments = mock(AttachmentService.class);
        when(attachments.requireBindable(any(), any())).thenReturn(List.of());
        return attachments;
    }

    @AfterEach
    void cleanUp() throws InterruptedException {
        // 先让还活着的运行停下来，再从库里删行。
        // 顺序反过来的话，工作线程可能在删除之后才把 assistant 消息写进去 ——
        // 留下一条谁都清不掉的孤儿消息（SessionServiceTest 断言过 messages 表的行数）。
        for (ChatSession session : created) {
            registry.cancel(session.getId());
        }
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
        for (ChatSession session : created) {
            while (registry.isRunning(session.getId()) && System.nanoTime() < deadline) {
                Thread.sleep(20);
            }
        }
        // 非事务用例：把自己写进 loom_test 的两张表的行删干净（其余测试都靠事务回滚）
        for (ChatSession session : created) {
            messageMapper.delete(new LambdaQueryWrapper<ChatMessage>()
                    .eq(ChatMessage::getSessionId, session.getId()));
            sessionMapper.deleteById(session.getId());
        }
        created.clear();
    }

    // ------------------------------------------------------------ 互斥

    @Test
    @DisplayName("★ 会话 A 在跑时，同一站点的会话 B 发起 → 409 SITE_BUSY，消息里带标题与秒数")
    void anotherSessionOfTheSameSiteIsRejected() throws Exception {
        BlockingAdapter adapter = new BlockingAdapter();
        runs = newRunService(adapter);
        ChatSession a = newSession(SITE, "第 2 次改动");
        ChatSession b = newSession(SITE, "第 3 次改动");

        runs.run(user(), a.getId(), "先改一下首页");
        assertThat(adapter.awaitStarted()).as("A 必须真的跑起来").isTrue();
        Thread.sleep(1_100);

        BizException e = catchThrowableOfType(
                () -> runs.run(user(), b.getId(), "再改一下"),
                BizException.class);

        assertThat(e).as("同一站点的第二个会话不能同时跑").isNotNull();
        assertThat(e.errorCode()).isEqualTo(ErrorCode.SITE_BUSY);
        assertThat(e.getMessage())
                .as("必须指名道姓：是哪个会话、跑了多久、我现在能做什么")
                .contains("这个站点正在另一个会话里运行")
                .contains("第 2 次改动")
                .containsPattern("已 \\d+ 秒")
                .contains("切到那个会话去停止");

        // 冲突发生在落库之前：B 的会话状态与消息都不该被动过
        assertThat(sessions.requireById(b.getId()).getStatus())
                .as("抢锁失败不能留下「半开的一轮」")
                .isEqualTo(RunStatus.IDLE);
        assertThat(sessions.history(b.getId())).isEmpty();

        adapter.release();
        awaitSiteFree(SITE);

        // A 结束之后 B 能跑（锁真的还回去了）
        runs.run(user(), b.getId(), "再改一下");
        awaitSiteFree(SITE);
        assertThat(sessions.requireById(b.getId()).getStatus()).isEqualTo(RunStatus.DONE);
    }

    @Test
    @DisplayName("会话自己上一轮还在跑 → 仍然是 40004（站点锁不改变这条旧口径）")
    void sameSessionStillReportsRunAlreadyActive() throws Exception {
        BlockingAdapter adapter = new BlockingAdapter();
        runs = newRunService(adapter);
        ChatSession a = newSession(SITE, "主会话");

        runs.run(user(), a.getId(), "先改一下首页");
        assertThat(adapter.awaitStarted()).isTrue();

        BizException e = catchThrowableOfType(
                () -> runs.run(user(), a.getId(), "再改一下"),
                BizException.class);

        assertThat(e.errorCode()).isEqualTo(ErrorCode.RUN_ALREADY_ACTIVE);
        assertThat(e.getMessage()).contains("上一轮还在运行");

        adapter.release();
        awaitSiteFree(SITE);
    }

    @Test
    @DisplayName("★ 不同站点的会话可以并发：锁是按站点的，不该互斥")
    void differentSitesDoNotBlockEachOther() throws Exception {
        BlockingAdapter adapter = new BlockingAdapter();
        runs = newRunService(adapter);
        ChatSession a = newSession(SITE, "A 的会话");
        ChatSession b = newSession(OTHER_SITE, "B 的会话");

        runs.run(user(), a.getId(), "改 A");
        assertThat(adapter.awaitStarted()).isTrue();

        assertThatCode(() -> runs.run(user(), b.getId(), "改 B"))
                .as("另一个站点有自己的工作目录，没有理由被挡住")
                .doesNotThrowAnyException();

        assertThat(registry.siteOccupancy(SITE).sessionId()).isEqualTo(a.getId());
        assertThat(registry.siteOccupancy(OTHER_SITE).sessionId()).isEqualTo(b.getId());
        assertThat(registry.isRunning(a.getId())).isTrue();
        assertThat(registry.isRunning(b.getId())).isTrue();

        adapter.release();
        awaitSiteFree(SITE);
        awaitSiteFree(OTHER_SITE);
    }

    // ------------------------------------------------------------ 四种终态都要放锁

    @Test
    @DisplayName("★ 终态①正常完成：站点锁归还，这个站点还能继续跑")
    void successReleasesTheSite() throws Exception {
        runs = newRunService(instantAdapter());
        ChatSession a = newSession(SITE, "第一次改动");

        runs.run(user(), a.getId(), "写一个首页");
        awaitSiteFree(SITE);
        assertThat(sessions.requireById(a.getId()).getStatus()).isEqualTo(RunStatus.DONE);

        // 能再次发起 = 锁真的放开了
        assertThatCode(() -> runs.run(user(), a.getId(), "再改一下")).doesNotThrowAnyException();
        awaitSiteFree(SITE);
    }

    @Test
    @DisplayName("★ 终态②运行失败：站点锁同样归还（失败最容易被忘记收尾）")
    void failureReleasesTheSite() throws Exception {
        runs = newRunService(failingAdapter());
        ChatSession a = newSession(SITE, "第一次改动");

        runs.run(user(), a.getId(), "写一个首页");
        awaitSiteFree(SITE);
        assertThat(sessions.requireById(a.getId()).getStatus()).isEqualTo(RunStatus.ERROR);

        ChatSession b = newSession(SITE, "第 2 次改动");
        assertThatCode(() -> runs.run(user(), b.getId(), "换成另一个会话再试"))
                .as("上一个会话失败了，另一个会话必须还能跑")
                .doesNotThrowAnyException();
        awaitSiteFree(SITE);
    }

    @Test
    @DisplayName("★ 终态③被取消：站点锁同样归还（用户点了停止，不能把站点也锁死）")
    void cancelReleasesTheSite() throws Exception {
        BlockingAdapter adapter = new BlockingAdapter();
        runs = newRunService(adapter);
        ChatSession a = newSession(SITE, "主会话");

        runs.run(user(), a.getId(), "写很长的一个首页");
        assertThat(adapter.awaitStarted()).isTrue();
        assertThat(runs.cancelRun(OWNER, a.getId()).message()).isEqualTo("已请求停止");

        awaitSiteFree(SITE);
        assertThat(sessions.requireById(a.getId()).getStatus()).isEqualTo(RunStatus.IDLE);

        ChatSession b = newSession(SITE, "第 2 次改动");
        assertThatCode(() -> runs.run(user(), b.getId(), "接着改"))
                .as("取消之后另一个会话必须能跑")
                .doesNotThrowAnyException();
        // B 也用的是会挂着的适配器：放它跑完，别把它的锁留到这个用例之后
        adapter.release();
        awaitSiteFree(SITE);
    }

    @Test
    @DisplayName("★ 终态④运行超时：站点锁同样归还（超时最容易漏，漏了站点会永久卡死）")
    void timeoutReleasesTheSite() throws Exception {
        BlockingAdapter adapter = new BlockingAdapter();
        runs = newRunService(adapter);
        ChatSession a = newSession(SITE, "主会话");

        runs.run(user(), a.getId(), "写很长的一个首页");
        assertThat(adapter.awaitStarted()).isTrue();

        // 真实环境里这是 SseEmitter 的异步请求超时回调，单测里直接驱动同一个入口
        runs.timeout(a.getId());

        awaitSiteFree(SITE);
        assertThat(sessions.requireById(a.getId()).getStatus()).isEqualTo(RunStatus.IDLE);

        ChatSession b = newSession(SITE, "第 2 次改动");
        assertThatCode(() -> runs.run(user(), b.getId(), "超时之后重新发起"))
                .as("超时之后这个站点必须还能跑，否则只能重启进程")
                .doesNotThrowAnyException();
        adapter.release();
        awaitSiteFree(SITE);
    }

    @Test
    @DisplayName("★ 抢到站点锁之后、运行开始之前就失败（引擎不存在）→ 锁也要归还")
    void failureBeforeTheRunStartsAlsoReleasesTheSite() {
        when(catalog.requireAgent("broken")).thenThrow(new BizException(ErrorCode.AGENT_UNKNOWN));
        runs = newRunService(instantAdapter());
        ChatSession broken = sessions.create(SITE, OWNER, "坏引擎", "broken", "deepseek-flash", "");
        created.add(broken);

        BizException e = catchThrowableOfType(
                () -> runs.run(user(), broken.getId(), "起不来的那种"),
                BizException.class);

        assertThat(e.errorCode()).isEqualTo(ErrorCode.AGENT_UNKNOWN);
        assertThat(registry.siteOccupancy(SITE))
                .as("同步段就失败的那条路也要放锁，否则站点永久停在「另一个会话正在运行」")
                .isNull();

        ChatSession a = newSession(SITE, "正常会话");
        assertThatCode(() -> runs.run(user(), a.getId(), "照常跑"))
                .doesNotThrowAnyException();
    }

    // ------------------------------------------------------------ 辅助

    private ChatSession newSession(String siteId, String title) {
        ChatSession session = sessions.create(siteId, OWNER, title, "dsh", "deepseek-flash", "");
        created.add(session);
        return session;
    }

    /**
     * 装一个只跑假适配器的 {@link RunService}：目录、额度、站点回调全部 mock 掉。
     *
     * <p>每次调用都给一个新的 {@link RunRegistry}（站点锁也在里面）—— 上一个用例的锁
     * 不该影响下一个。
     */
    private RunService newRunService(AgentAdapter adapter) {
        registry = new RunRegistry();
        AgentAdapterRegistry adapters = mock(AgentAdapterRegistry.class);
        when(adapters.resolve(any(AgentDef.class), any(ModelDef.class), any())).thenReturn(adapter);
        return new RunService(sessions, catalog, adapters, registry,
                mock(WorkspaceStore.class), emptySiteHook(),
                mock(ModelUsageService.class), mock(SettingsService.class));
    }

    /**
     * 等站点锁被归还。
     *
     * <p>断言就落在"锁"上，而不是"某个字段变了"：这个测试类关心的全部事实就是它。
     * 会话级的登记由 {@code RunService} 的 {@code finally} 一并撤掉（同一个代码块）。
     */
    private void awaitSiteFree(String siteId) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
        while (registry.siteOccupancy(siteId) != null && System.nanoTime() < deadline) {
            Thread.sleep(20);
        }
        assertThat(registry.siteOccupancy(siteId))
                .as("站点 %s 的运行结束后必须归还站点锁", siteId)
                .isNull();
    }

    @SuppressWarnings("unchecked")
    private static ObjectProvider<SiteRunHook> emptySiteHook() {
        ObjectProvider<SiteRunHook> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(null);
        return provider;
    }

    private static User user() {
        User user = new User();
        user.setId(OWNER);
        user.setEmail(OWNER + "@loom.local");
        user.setNickname("站点锁测试");
        return user;
    }

    private static AgentDef agent() {
        AgentDef def = new AgentDef();
        def.setId("dsh");
        def.setName("DSH");
        def.setKind(AgentDef.KIND_CLI);
        def.setCommand("dsh --profile headless {prompt}");
        def.setProtocols(new ArrayList<>(List.of("OPENAI")));
        return def;
    }

    private static ModelDef model() {
        ModelDef def = new ModelDef();
        def.setId("deepseek-flash");
        def.setName("DeepSeek Flash");
        def.setProtocols(new ArrayList<>(List.of("OPENAI")));
        return def;
    }

    /** 立刻跑完的适配器 */
    private static AgentAdapter instantAdapter() {
        return new AgentAdapter() {
            @Override
            public String id() {
                return "instant";
            }

            @Override
            public void run(RunContext context, EventSink sink) {
                sink.status("写完了");
                sink.delta("好了。");
            }
        };
    }

    /** 立刻失败的适配器（例如 harness 以非 0 退出） */
    private static AgentAdapter failingAdapter() {
        return new AgentAdapter() {
            @Override
            public String id() {
                return "failing";
            }

            @Override
            public void run(RunContext context, EventSink sink) {
                sink.status("harness 崩了");
                throw new IllegalStateException("harness 以 127 退出：找不到命令");
            }
        };
    }

    /**
     * 会一直挂着的适配器：把一次运行"卡在运行中"，用来观察锁。
     *
     * <p>{@link #release()} 放它正常跑完；被取消 / 超时 / 中断时按真实适配器的形状
     * 抛一个普通异常（{@code api-direct} 就是这么死的：模型调用被中断包装成调用失败），
     * 于是走 {@code RunService} 里"取消"的收尾分支。
     */
    private static final class BlockingAdapter implements AgentAdapter {

        private final CountDownLatch started = new CountDownLatch(1);
        private final CountDownLatch release = new CountDownLatch(1);

        @Override
        public String id() {
            return "blocking";
        }

        @Override
        public void run(RunContext context, EventSink sink) {
            sink.status("harness 正在改首页");
            started.countDown();
            while (!context.isCancelled()) {
                try {
                    if (release.await(20, TimeUnit.MILLISECONDS)) {
                        return;
                    }
                } catch (InterruptedException e) {
                    break;
                }
            }
            throw new IllegalStateException("调用模型失败：java.lang.InterruptedException");
        }

        boolean awaitStarted() throws InterruptedException {
            return started.await(5, TimeUnit.SECONDS);
        }

        void release() {
            release.countDown();
        }
    }
}
