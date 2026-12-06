package com.loom.agent.service;

import com.loom.agent.AgentTestApplication;
import com.loom.agent.model.ChatMessage;
import com.loom.agent.model.ChatSession;
import com.loom.agent.model.ModelDef;
import com.loom.agent.model.RunStatus;
import com.loom.agent.model.ToolEvent;
import com.loom.agent.repository.MessageMapper;
import com.loom.agent.repository.ModelMapper;
import com.loom.agent.repository.SessionMapper;
import com.loom.common.api.BizException;
import com.loom.common.api.ErrorCode;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 会话与消息的集成测试。
 *
 * <p>迁移前每个会话的消息在 {@code data/messages/{sessionId}.json} 里，
 * 现在落在 {@code messages} 表（会话内顺序由 {@code seq} 保证）。
 * 断言逻辑保持不变，只是"重启后还在"改成"从库里重新查回来"。
 */
@SpringBootTest(classes = AgentTestApplication.class)
@Transactional
class SessionServiceTest {

    private static final String OWNER = "u_1";

    @Autowired
    private SessionService sessions;

    @Autowired
    private SessionMapper sessionMapper;

    @Autowired
    private MessageMapper messageMapper;

    @Autowired
    private ModelMapper modelMapper;

    @Autowired
    private CatalogService catalog;

    private ChatSession newSession() {
        return sessions.create("site_1", OWNER, "第一版", "dsh", "deepseek-flash", "system prompt");
    }

    @Test
    @DisplayName("创建会话：ID 前缀、初始 IDLE、绑定站点")
    void createSession() {
        ChatSession session = newSession();

        assertThat(session.getId()).startsWith("ses_");
        assertThat(session.getSiteId()).isEqualTo("site_1");
        assertThat(session.getStatus()).isEqualTo(RunStatus.IDLE);
        assertThat(session.getSystemPrompt()).isEqualTo("system prompt");
    }

    @Test
    @DisplayName("创建时校验 Agent+模型组合：停用的模型建不了会话")
    void createValidatesCombination() {
        // 先让种子落库（读目录会补缺），再把它停用
        ModelDef disabled = catalog.requireModel("deepseek-v4-pro");
        disabled.setEnabled(false);
        modelMapper.updateById(disabled);

        assertThatThrownBy(() ->
                sessions.create("site_1", OWNER, "x", "dsh", "deepseek-v4-pro", ""))
                .isInstanceOf(BizException.class)
                .extracting(e -> ((BizException) e).errorCode())
                .isEqualTo(ErrorCode.MODEL_UNKNOWN);

        // 未知引擎同样拒绝，且给出的是引擎错误码而不是模型错误码
        assertThatThrownBy(() ->
                sessions.create("site_1", OWNER, "x", "nope", "deepseek-flash", ""))
                .isInstanceOf(BizException.class)
                .extracting(e -> ((BizException) e).errorCode())
                .isEqualTo(ErrorCode.AGENT_UNKNOWN);
    }

    @Test
    @DisplayName("beginRun 落用户消息并置 RUNNING；同一会话不能并发")
    void beginRunIsExclusive() {
        ChatSession session = newSession();

        sessions.beginRun(OWNER, session.getId(), "做一个花房网站");

        ChatSession running = sessions.requireOwned(OWNER, session.getId());
        assertThat(running.getStatus()).isEqualTo(RunStatus.RUNNING);
        assertThat(sessions.history(session.getId())).hasSize(1);

        assertThatThrownBy(() -> sessions.beginRun(OWNER, session.getId(), "再来一次"))
                .isInstanceOf(BizException.class)
                .extracting(e -> ((BizException) e).errorCode())
                .isEqualTo(ErrorCode.RUN_ALREADY_ACTIVE);
    }

    @Test
    @DisplayName("finishRun 追加 assistant 消息、状态为 DONE、累计 token（不碰上下文占用）")
    void finishRun() {
        ChatSession session = newSession();
        sessions.beginRun(OWNER, session.getId(), "你好");

        List<ToolEvent> events = List.of(
                new ToolEvent("e_1", "read", "读取站点", "public/", "done", 100));
        sessions.finishRun(session.getId(), "做好了。", events, 500);

        ChatSession done = sessions.requireById(session.getId());
        assertThat(done.getStatus()).isEqualTo(RunStatus.DONE);
        assertThat(done.getTokens()).isEqualTo(500);
        assertThat(done.getContextUsed())
                .as("上下文占用由 recordContextUsed 单独写（它要覆盖三种结局），finishRun 不编造")
                .isZero();

        List<ChatMessage> history = sessions.history(session.getId());
        assertThat(history).hasSize(2);
        assertThat(history.get(0).getRole()).isEqualTo(ChatMessage.ROLE_USER);
        assertThat(history.get(1).getRole()).isEqualTo(ChatMessage.ROLE_ASSISTANT);
        assertThat(history.get(1).getEvents()).hasSize(1);
        // events 列是 TEXT 里的 JSON，读回来必须还是 ToolEvent 而不是 Map
        Object event = history.get(1).getEvents().get(0);
        assertThat(event).isInstanceOf(ToolEvent.class);
        assertThat(((ToolEvent) event).kind()).isEqualTo("read");
        assertThat(((ToolEvent) event).duration()).isEqualTo(100);
    }

    @Test
    @DisplayName("消息 seq 从 1 递增且不重复")
    void messageSeqIsSequential() {
        ChatSession session = newSession();
        sessions.appendMessage(session.getId(), ChatMessage.ROLE_USER, "a", List.of());
        sessions.appendMessage(session.getId(), ChatMessage.ROLE_ASSISTANT, "b", List.of());
        sessions.appendMessage(session.getId(), ChatMessage.ROLE_USER, "c", List.of());

        assertThat(sessions.history(session.getId()))
                .extracting(ChatMessage::getSeq)
                .containsExactly(1, 2, 3);
    }

    @Test
    @DisplayName("不同会话的消息互不干扰")
    void messagesAreIsolatedPerSession() {
        ChatSession first = newSession();
        ChatSession second = sessions.create("site_2", OWNER, "第二版", "dsh", "deepseek-flash", "");

        sessions.appendMessage(first.getId(), ChatMessage.ROLE_USER, "给第一个", List.of());
        sessions.appendMessage(second.getId(), ChatMessage.ROLE_USER, "给第二个", List.of());

        assertThat(sessions.history(first.getId())).hasSize(1)
                .extracting(ChatMessage::getContent).containsExactly("给第一个");
        assertThat(sessions.history(second.getId())).hasSize(1)
                .extracting(ChatMessage::getContent).containsExactly("给第二个");
    }

    @Test
    @DisplayName("运行中不允许切换 Agent / 模型")
    void cannotSwitchWhileRunning() {
        ChatSession session = newSession();
        sessions.beginRun(OWNER, session.getId(), "hi");

        assertThatThrownBy(() ->
                sessions.updateConfig(OWNER, session.getId(), "dsh", "deepseek-v4-pro", null))
                .isInstanceOf(BizException.class)
                .extracting(e -> ((BizException) e).errorCode())
                .isEqualTo(ErrorCode.RUN_ALREADY_ACTIVE);
    }

    @Test
    @DisplayName("空闲时可以切换，且切换后组合必须合法")
    void canSwitchWhenIdle() {
        ChatSession session = newSession();

        ChatSession updated = sessions.updateConfig(
                OWNER, session.getId(), "dsh", "deepseek-v4-pro", "新提示词");

        assertThat(updated.getAgentId()).isEqualTo("dsh");
        assertThat(updated.getModelId()).isEqualTo("deepseek-v4-pro");
        assertThat(updated.getSystemPrompt()).isEqualTo("新提示词");

        // 目录里没有的引擎 → 组合不成立，拒绝写入
        assertThatThrownBy(() ->
                sessions.updateConfig(OWNER, session.getId(), "nope", "deepseek-flash", null))
                .isInstanceOf(BizException.class)
                .extracting(e -> ((BizException) e).errorCode())
                .isEqualTo(ErrorCode.AGENT_UNKNOWN);
    }

    @Test
    @DisplayName("别人的会话查不到、改不了")
    void isolatedBetweenOwners() {
        ChatSession session = newSession();

        assertThat(sessions.findOwned("u_other", session.getId())).isEmpty();
        assertThatThrownBy(() -> sessions.requireOwned("u_other", session.getId()))
                .isInstanceOf(BizException.class)
                .extracting(e -> ((BizException) e).errorCode())
                .isEqualTo(ErrorCode.SESSION_NOT_FOUND);
    }

    @Test
    @DisplayName("★ 上下文占用 = 最近一次模型调用的真实 token 数：不 +7、不封顶 96")
    void contextUsedIsLastCallTokens() {
        ChatSession session = newSession();

        sessions.beginRun(OWNER, session.getId(), "第 1 轮");
        sessions.finishRun(session.getId(), "ok", List.of(), 120);
        sessions.recordContextUsed(session.getId(), 8_432);

        assertThat(sessions.requireById(session.getId()).getContextUsed())
                .as("第一次调用的真实 token 数（不是 7，也没有被 96 截断）")
                .isEqualTo(8_432);

        sessions.beginRun(OWNER, session.getId(), "第 2 轮");
        sessions.finishRun(session.getId(), "ok", List.of(), 90);
        sessions.recordContextUsed(session.getId(), 21_509);

        ChatSession done = sessions.requireById(session.getId());
        assertThat(done.getContextUsed())
                .as("覆盖而不是累加：8_432 + 21_509 会算出 29_941，那是额度口径")
                .isEqualTo(21_509);
        assertThat(done.getTokens())
                .as("tokens 才是累计值（额度账本），与上下文是两个量")
                .isEqualTo(210);

        // 后面的轮次没拿到 usage（<=0）时保留上一次的真实值，别擦成 0
        sessions.recordContextUsed(session.getId(), 0);
        assertThat(sessions.requireById(session.getId()).getContextUsed()).isEqualTo(21_509);
    }

    @Test
    @DisplayName("上下文占用可以超过 96（真实 token 数，没有上限这一说）")
    void contextUsedIsNotCapped() {
        ChatSession session = newSession();
        sessions.beginRun(OWNER, session.getId(), "跑一轮");

        sessions.recordContextUsed(session.getId(), 512_000);

        assertThat(sessions.requireById(session.getId()).getContextUsed()).isEqualTo(512_000);
    }

    @Test
    @DisplayName("会话与消息重启后仍在")
    void survivesRestart() {
        ChatSession session = newSession();
        sessions.beginRun(OWNER, session.getId(), "你好");
        sessions.finishRun(session.getId(), "好了", List.of(), 100);

        // 迁移前这里会 new 一套仓储 + Service 来"模拟重启"；
        // 现在 Service 没有内存状态，直接查库就等价于换一个进程重新读：
        assertThat(sessionMapper.selectById(session.getId()).getTokens()).isEqualTo(100);
        assertThat(messageMapper.selectList(null)).hasSize(2);
        assertThat(sessions.history(session.getId())).hasSize(2);
    }
}
