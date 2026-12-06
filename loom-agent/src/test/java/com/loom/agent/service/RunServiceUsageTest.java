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
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 「上下文占用」这条链路的集成测试：适配器报 usage → {@code RunService} 记账 → 落库。
 *
 * <p>钉住两件事，它们以前都是假的：
 * <ol>
 *   <li>{@code sessions.context_used} 记的是<b>最近一次模型调用的真实 token 数</b>
 *       （以前是 {@code min(96, 上一轮 + 7)}，跟真实 token 毫无关系）；</li>
 *   <li>{@code sessions.tokens} 仍然是<b>累加</b>值 —— 额度与上下文是两个量，
 *       不能因为改了后者就把前者一起改掉。</li>
 * </ol>
 *
 * <h3>为什么这个类不用 {@code @Transactional}</h3>
 * {@code RunService} 把 {@code adapter.run(...)} 放到虚拟线程上跑，而测试事务里的数据
 * 只有测试线程可见 —— 加了事务，工作线程连 {@code sessions} 那一行都查不到，用例根本跑不起来。
 * 所以这里<b>手工收拾现场</b>：只往 {@code sessions} / {@code messages} 两张表写数据，
 * 结束后按 id 删干净；目录（engines / models）用 mock 顶掉，一行种子都不会落库，
 * 于是 {@code loom_test} 跑完仍然是空的。
 */
@SpringBootTest(classes = AgentTestApplication.class)
class RunServiceUsageTest {

    private static final String OWNER = "u_usage_owner";

    /** 假适配器报的两次「这一次调用」的用量：后一次必须覆盖前一次 */
    private static final int FIRST_CALL_TOKENS = 4_200;
    private static final int SECOND_CALL_TOKENS = 8_600;

    @Autowired
    private SessionMapper sessionMapper;

    @Autowired
    private MessageMapper messageMapper;

    private RunRegistry registry;
    private CatalogService catalog;
    private SessionService sessions;
    private RunService runs;
    private ChatSession session;

    @BeforeEach
    void setUp() {
        catalog = mock(CatalogService.class);
        when(catalog.requireAgent("dsh")).thenReturn(agent());
        when(catalog.requireModel("deepseek-flash")).thenReturn(model());

        sessions = new SessionService(sessionMapper, messageMapper, catalog, attachmentService());
        runs = newRunService(twoTurnAdapter());

        session = sessions.create("site_usage", OWNER, "第一版", "dsh", "deepseek-flash", "");
    }

    /**
     * 附件服务替身：这些用例跑的都是<b>纯文字</b>的一轮，附件那一段不该参与。
     *
     * <p>stub 掉 {@code requireBindable} 是为了让"一次都没带图"这条路真的什么都不做 ——
     * 没人 stub 时 Mockito 返回 {@code null}，虽然 {@code bindToMessage} 与
     * {@code BeginRun} 都挡得住 null，但那属于"碰巧没炸"，不是我们要断言的契约。
     */
    private AttachmentService attachmentService() {
        AttachmentService attachments = mock(AttachmentService.class);
        when(attachments.requireBindable(any(), any())).thenReturn(List.of());
        return attachments;
    }

    @AfterEach
    void cleanUp() {
        // 非事务用例：把自己写进 loom_test 的两张表的行删干净（其余测试都靠事务回滚）
        if (session == null) {
            return;
        }
        messageMapper.delete(new LambdaQueryWrapper<ChatMessage>()
                .eq(ChatMessage::getSessionId, session.getId()));
        sessionMapper.deleteById(session.getId());
    }

    @Test
    @DisplayName("★ 跑一轮：库里的 context_used 等于最后一次调用的 token 数，tokens 是累加值")
    void contextUsedIsTheLastCallTokens() throws Exception {
        runs.run(user(OWNER), session.getId(), "做一个花房首页");
        awaitFinished();

        ChatSession done = sessions.requireById(session.getId());
        assertThat(done.getStatus()).isEqualTo(RunStatus.DONE);
        assertThat(done.getContextUsed())
                .as("上下文占用 = 最近一次模型调用（%d），不是两次相加，也不是别处编出来的值",
                        SECOND_CALL_TOKENS)
                .isEqualTo(SECOND_CALL_TOKENS);
        assertThat(done.getTokens())
                .as("额度账本仍然是累加：%d + %d", FIRST_CALL_TOKENS, SECOND_CALL_TOKENS)
                .isEqualTo(FIRST_CALL_TOKENS + SECOND_CALL_TOKENS);

        // 这一轮的回复也照常落库（收尾没被"新加的记账"挤掉）
        List<ChatMessage> history = sessions.history(session.getId());
        assertThat(history).hasSize(2);
        assertThat(history.get(1).getContent()).isEqualTo("好了。");
    }

    @Test
    @DisplayName("一轮里没拿到任何 usage（tokens<=0）时不动 context_used，别把真实值擦成 0")
    void keepsPreviousContextWhenNoUsageReported() throws Exception {
        sessions.recordContextUsed(session.getId(), 5_120);
        runs = newRunService(silentAdapter());

        runs.run(user(OWNER), session.getId(), "再改一下");
        awaitFinished();

        assertThat(sessions.requireById(session.getId()).getContextUsed())
                .as("宁可停在上一轮的真实值，也不报一个编出来的 0")
                .isEqualTo(5_120);
    }

    @Test
    @DisplayName("★ 停止：取消信号打断模型调用时按「运行已取消」收尾，会话回 IDLE 而不是卡在 RUNNING")
    void cancelDuringModelCallEndsIdle() throws Exception {
        runs = newRunService(cancellableAdapter());
        runs.run(user(OWNER), session.getId(), "写一个很长的首页");

        Thread.sleep(150);
        assertThat(runs.cancelRun(OWNER, session.getId()).message()).isEqualTo("已请求停止");
        awaitFinished();

        ChatSession done = sessions.requireById(session.getId());
        assertThat(done.getStatus())
                .as("停在 RUNNING 的话，下一轮会直接撞上 40004「上一轮正在运行」")
                .isEqualTo(RunStatus.IDLE);
        assertThat(done.getContextUsed())
                .as("被取消的那一轮也已经花掉了 prompt tokens，上下文照写")
                .isEqualTo(1_700);
    }

    // ------------------------------------------------------------ 辅助

    /**
     * 装一个只跑假适配器的 {@link RunService}：目录、额度、站点回调全部 mock 掉。
     *
     * <p>每次调用都给一个新的 {@link RunRegistry} —— 上一个用例的结束快照不该影响下一个。
     */
    private RunService newRunService(AgentAdapter adapter) {
        registry = new RunRegistry();
        AgentAdapterRegistry adapters = mock(AgentAdapterRegistry.class);
        when(adapters.resolve(any(AgentDef.class), any(ModelDef.class), any())).thenReturn(adapter);
        return new RunService(sessions, catalog, adapters, registry,
                mock(WorkspaceStore.class), emptySiteHook(),
                mock(ModelUsageService.class), mock(SettingsService.class));
    }

    /** 等这一轮真的结束：注册表空了 = {@code finally} 里的记账（含落库）已经走完 */
    private void awaitFinished() throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
        while (registry.isRunning(session.getId()) && System.nanoTime() < deadline) {
            Thread.sleep(20);
        }
        assertThat(registry.isRunning(session.getId()))
                .as("这一轮要在 20 秒内结束")
                .isFalse();
    }

    /** 两个 turn，各报一次「这一次调用」的用量 */
    private static AgentAdapter twoTurnAdapter() {
        return new AgentAdapter() {
            @Override
            public String id() {
                return "two-turn";
            }

            @Override
            public void run(RunContext context, EventSink sink) {
                sink.status("第一次调用模型");
                sink.usage(FIRST_CALL_TOKENS);
                sink.status("第二次调用模型");
                sink.usage(SECOND_CALL_TOKENS);
                sink.delta("好了。");
            }
        };
    }

    /** 一次 usage 都不报的适配器（拿不到上游 usage 的引擎就长这样） */
    private static AgentAdapter silentAdapter() {
        return new AgentAdapter() {
            @Override
            public String id() {
                return "silent";
            }

            @Override
            public void run(RunContext context, EventSink sink) {
                sink.status("这次拿不到 usage");
                sink.delta("好了。");
            }
        };
    }

    /**
     * 模拟 api-direct 被取消时的真实形状：取消打的是线程中断，
     * 模型客户端把它包成了一次普通的调用失败（而不是 {@code RunCancelledException}）。
     */
    private static AgentAdapter cancellableAdapter() {
        return new AgentAdapter() {
            @Override
            public String id() {
                return "cancellable";
            }

            @Override
            public void run(RunContext context, EventSink sink) {
                sink.usage(1_700);
                while (!context.isCancelled()) {
                    try {
                        Thread.sleep(20);
                    } catch (InterruptedException e) {
                        break;
                    }
                }
                throw new IllegalStateException("调用模型失败：java.lang.InterruptedException");
            }
        };
    }

    @SuppressWarnings("unchecked")
    private static ObjectProvider<SiteRunHook> emptySiteHook() {
        ObjectProvider<SiteRunHook> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(null);
        return provider;
    }

    private static User user(String id) {
        User user = new User();
        user.setId(id);
        user.setEmail(id + "@loom.local");
        user.setNickname("用量测试");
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
}
