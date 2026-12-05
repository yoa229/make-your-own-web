package com.loom.agent.service;

import com.loom.agent.adapter.AgentAdapter;
import com.loom.agent.adapter.AgentAdapterRegistry;
import com.loom.agent.adapter.EventSink;
import com.loom.agent.adapter.RunCancelledException;
import com.loom.agent.adapter.RunContext;
import com.loom.agent.model.AgentDef;
import com.loom.agent.model.ChatMessage;
import com.loom.agent.model.ChatSession;
import com.loom.agent.model.ModelDef;
import com.loom.agent.model.ToolEvent;
import com.loom.common.api.BizException;
import com.loom.common.api.ErrorCode;
import com.loom.common.port.SiteRunHook;
import com.loom.common.settings.AppSetting;
import com.loom.common.settings.SettingsService;
import com.loom.common.workspace.WorkspaceStore;
import com.loom.user.model.User;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Service;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 一次 Agent 运行的编排。
 *
 * <p>职责边界很窄：<b>只负责</b>鉴权后的会话推进、适配器调度、SSE 事件转发、收尾落库。
 * "具体怎么生成站点"完全在 {@code AgentAdapter} 里，"运行完站点怎么变"通过
 * {@link SiteRunHook} 交给站点模块 —— 所以换 Agent 不用改这个类，站点模块不存在也能跑。
 *
 * <p>额度在这里收口：执行前 {@link ModelUsageService#ensureQuota} 判断平台免费额度够不够，
 * 执行后（{@code finally}）用上游返回的真实 usage 记账。额度只约束
 * {@code category='system'} 且<b>不归调用者自己</b>的平台模型（用户自建模型用自己的 Key；
 * 平台模型的 owner 是出这把 Key 的管理员，他自己用不设限）。
 */
@Service
public class RunService {

    private static final Logger log = LoggerFactory.getLogger(RunService.class);

    private final SessionService sessions;
    private final CatalogService catalog;
    private final AgentAdapterRegistry adapters;
    private final RunRegistry registry;
    private final WorkspaceStore workspace;
    private final ObjectProvider<SiteRunHook> siteHook;
    private final ModelUsageService usage;
    private final SettingsService settings;

    /** Java 21 虚拟线程：一次运行就是一个长期阻塞的任务，不该占用平台线程 */
    private final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();

    public RunService(
            SessionService sessions,
            CatalogService catalog,
            AgentAdapterRegistry adapters,
            RunRegistry registry,
            WorkspaceStore workspace,
            ObjectProvider<SiteRunHook> siteHook,
            ModelUsageService usage,
            SettingsService settings
    ) {
        this.sessions = sessions;
        this.catalog = catalog;
        this.adapters = adapters;
        this.registry = registry;
        this.workspace = workspace;
        this.siteHook = siteHook;
        this.usage = usage;
        this.settings = settings;
    }

    // ------------------------------------------------------------ 对外

    /**
     * 开始一轮运行，立即返回 SSE 流。
     */
    public SseEmitter run(User owner, String sessionId, String content) {
        // 同步段：互斥检查 + 落用户消息 + 置 RUNNING（失败直接抛给控制器的统一异常处理）
        ChatSession session = sessions.beginRun(owner.getId(), sessionId, content);

        AgentDef agent = catalog.requireAgent(session.getAgentId());
        ModelDef model = catalog.requireModel(session.getModelId());

        List<ChatMessage> history = sessions.history(sessionId);
        // 最后一条是本轮用户输入，从"历史"里剔除
        if (!history.isEmpty()) {
            history = history.subList(0, history.size() - 1);
        }
        List<ChatMessage> finalHistory = history;

        String siteId = session.getSiteId();
        Path publicDir = workspace.publicDir(siteId);

        // 单次运行超时可调（app_settings 的 run-timeout-seconds），改完下一轮生效
        long timeoutMs = Math.max(30, settings.intValue(AppSetting.RUN_TIMEOUT_SECONDS)) * 1000L;
        SseEmitter emitter = new SseEmitter(timeoutMs);
        RunRegistry.ActiveRun active = registry.register(sessionId);

        // 超时由框架触发，这里把取消信号打给工作线程
        emitter.onTimeout(() -> {
            log.warn("[agent] 会话 {} 运行超时，已请求取消", sessionId);
            active.cancel();
        });

        executor.submit(() -> execute(
                emitter, active, session, agent, model, finalHistory, content, siteId, publicDir));

        return emitter;
    }

    /** 取消正在运行的任务；没有正在运行的任务时返回 false */
    public boolean cancel(String ownerId, String sessionId) {
        sessions.requireOwned(ownerId, sessionId);
        return registry.cancel(sessionId);
    }

    // ------------------------------------------------------------ 异步执行

    private void execute(
            SseEmitter emitter,
            RunRegistry.ActiveRun active,
            ChatSession session,
            AgentDef agent,
            ModelDef model,
            List<ChatMessage> history,
            String content,
            String siteId,
            Path publicDir
    ) {
        String sessionId = session.getId();
        active.bind(Thread.currentThread());

        List<ToolEvent> events = new ArrayList<>();
        StringBuilder reply = new StringBuilder();
        ClientGone clientGone = new ClientGone();
        TokenTally tally = new TokenTally();
        AtomicInteger thinkingChars = new AtomicInteger();

        EventSink sink = new EventSink() {
            @Override
            public void status(String message) {
                send(clientGone, emitter, "status", Map.of(
                        "message", message,
                        "agent", agent.getId(),
                        "model", model.getId()));
            }

            @Override
            public void tool(ToolEvent event) {
                events.add(event);
                send(clientGone, emitter, "tool", event);
            }

            @Override
            public void delta(String text) {
                reply.append(text);
                send(clientGone, emitter, "delta", Map.of("delta", text));
            }

            /**
             * 思考内容：只推给前端展示（默认折叠的一行），不写进 reply、更不写进站点文件。
             * <p>边收边推：模型思考几十秒时用户能看见进度，而不是盯着一句"正在生成"。
             */
            @Override
            public void thinking(String text) {
                thinkingChars.addAndGet(text.length());
                send(clientGone, emitter, "thinking", Map.of("text", text));
            }

            @Override
            public void usage(int totalTokens) {
                // 上游返回的真实 usage：拿它记账，估算值只用于"够不够跑一次"的判断
                tally.add(totalTokens);
            }
        };

        try {
            // 平台免费额度：必须在"可能花 token、可能写文件"之前判断。
            // 超了就抛 FREE_QUOTA_EXHAUSTED，适配器根本不会被调用 —— 一个文件都不会写。
            usage.ensureQuota(session.getOwnerId(), model, estimateTokens(history, content, ""));

            AgentAdapter adapter = adapters.resolve(agent, model, session.getOwnerId());
            SiteRunHook.SiteBrief brief = siteBrief(siteId);
            RunContext context = new RunContext(
                    session.getOwnerId(), siteId,
                    brief == null ? null : brief.name(),
                    brief == null ? null : brief.category(),
                    publicDir, agent, model,
                    session.getSystemPrompt(), history, content, active::isCancelled);

            log.info("[agent] 会话 {} 开始运行 agent={} model={} adapter={}",
                    sessionId, agent.getId(), model.getId(), adapter.id());
            adapter.run(context, sink);

            int tokenDelta = tally.value() > 0
                    ? (int) Math.min(Integer.MAX_VALUE, tally.value())
                    : estimateTokens(history, content, reply.toString());
            sessions.finishRun(sessionId, reply.toString(), events, tokenDelta);

            Object siteView = notifySiteSucceeded(sessionId, siteId, tokenDelta);

            Map<String, Object> done = new LinkedHashMap<>();
            if (siteView != null) {
                done.put("site", siteView);
            }
            done.put("sessionId", sessionId);
            send(clientGone, emitter, "done", done);
            emitter.complete();
            log.info("[agent] 会话 {} 完成，{} 个工具事件，约 {} tokens，思考 {} 字",
                    sessionId, events.size(), tokenDelta, thinkingChars.get());

        } catch (RunCancelledException e) {
            sessions.markIdle(sessionId);
            log.info("[agent] 会话 {} 运行已取消", sessionId);
            send(clientGone, emitter, "error", Map.of(
                    "code", ErrorCode.RUN_CANCELLED.code(),
                    "message", ErrorCode.RUN_CANCELLED.defaultMessage()));
            emitter.complete();

        } catch (BizException e) {
            // 业务性失败（最典型的是没有可用 Key）要原样把错误码带给前端，
            // 不能被下面的兜底 catch 洗成"运行失败"，否则用户看到的是一句没说清的话
            log.warn("[agent] 会话 {} 无法运行: {}", sessionId, e.getMessage());
            sessions.markError(sessionId);
            notifySiteFailed(siteId, e.getMessage());
            send(clientGone, emitter, "error", Map.of(
                    "code", e.errorCode().code(),
                    "message", e.getMessage() == null ? e.errorCode().defaultMessage() : e.getMessage()));
            emitter.complete();

        } catch (Exception e) {
            log.error("[agent] 会话 {} 运行失败", sessionId, e);
            sessions.markError(sessionId);
            notifySiteFailed(siteId, e.getMessage());
            send(clientGone, emitter, "error", Map.of(
                    "code", ErrorCode.RUN_FAILED.code(),
                    "message", e.getMessage() == null ? "运行失败" : e.getMessage()));
            emitter.complete();

        } finally {
            // 不管成功、失败还是被取消：已经花掉的 token 都要记账（放在 finally 里，
            // 是因为"模型返回了、但后面解析/落盘/发布失败"同样消耗了额度）
            recordUsage(session, model, tally.value());
            registry.remove(sessionId);
        }
    }

    // ------------------------------------------------------------ 辅助

    /**
     * 记账。写失败只打 WARN：额度统计出错不应该让一次已经成功的运行变成失败。
     *
     * <p><b>所有模型都记</b>（用户自建模型也记）：账本既是"平台免费额度的消耗记录"，
     * 也是用户自己的用量展示。区别只在<b>校验</b>那一步 ——
     * {@link ModelUsageService#ensureQuota} 只拦 {@code category='system'} 的模型。
     */
    private void recordUsage(ChatSession session, ModelDef model, long tokens) {
        if (tokens <= 0 || model == null) {
            return;
        }
        try {
            usage.addTokens(session.getOwnerId(), model.getId(), tokens);
        } catch (Exception e) {
            log.warn("[agent] 会话 {} 的用量记录失败（user={}, model={}, {} tokens）：{}",
                    session.getId(), session.getOwnerId(), model.getId(), tokens, e.getMessage());
        }
    }

    /**
     * 站点的名字与分类 —— {@code cli} 引擎要把它们写进 harness 的提示词里。
     *
     * <p>站点模块没装配、或这个站点查不到时返回 null：适配器只用 {@code siteId}，
     * 不会因为"没有站名"就跑不了。
     */
    private SiteRunHook.SiteBrief siteBrief(String siteId) {
        SiteRunHook hook = siteHook.getIfAvailable();
        if (hook == null) {
            return null;
        }
        try {
            return hook.siteBrief(siteId);
        } catch (Exception e) {
            log.warn("[agent] 读取站点信息失败 site={}: {}", siteId, e.getMessage());
            return null;
        }
    }

    private Object notifySiteSucceeded(String sessionId, String siteId, int tokenDelta) {        SiteRunHook hook = siteHook.getIfAvailable();
        if (hook == null) {
            return null;
        }
        try {
            return hook.onRunSucceeded(siteId, sessionId, tokenDelta);
        } catch (Exception e) {
            // 站点侧失败不应该把已经成功的运行变成失败
            log.warn("[agent] 运行成功但站点回调失败 site={}: {}", siteId, e.getMessage());
            return null;
        }
    }

    private void notifySiteFailed(String siteId, String reason) {        SiteRunHook hook = siteHook.getIfAvailable();
        if (hook != null) {
            try {
                hook.onRunFailed(siteId, reason);
            } catch (Exception e) {
                log.warn("[agent] 站点失败回调出错 site={}: {}", siteId, e.getMessage());
            }
        }
    }

    /**
     * token 估算：按"字符数的 0.7 倍"粗估，最少 200。
     *
     * <p>它的用途只有一个 —— <b>执行前</b>判断"这一次大概率跑不跑得完"（
     * {@link ModelUsageService#ensureQuota}）。真正的记账用的是适配器回传的上游
     * {@code usage}（{@link EventSink#usage}）；拿不到时才退回这个估算值。
     */
    private static int estimateTokens(List<ChatMessage> history, String content, String reply) {
        int promptChars = content == null ? 0 : content.length();
        for (ChatMessage message : history) {
            promptChars += message.getContent() == null ? 0 : message.getContent().length();
        }
        int total = promptChars + (reply == null ? 0 : reply.length());
        return Math.max(200, (int) (total * 0.7));
    }

    private static void send(ClientGone clientGone, SseEmitter emitter, String name, Object data) {
        if (clientGone.value) {
            return;
        }
        try {
            emitter.send(SseEmitter.event().name(name).data(data, MediaType.APPLICATION_JSON));
        } catch (IOException | IllegalStateException e) {
            // 浏览器已经断开：继续把任务跑完（站点改动仍然有效），只是不再推送
            clientGone.value = true;
        }
    }

    /** 客户端断开标记；用可变持有对象避免给 sink 引入额外字段 */
    private static final class ClientGone {
        private boolean value;
    }

    /** 模型返回的真实 token 总量；适配器没报（或拿不到）时为 0 */
    private static final class TokenTally {
        private long value;

        private void add(int totalTokens) {
            if (totalTokens > 0) {
                value += totalTokens;
            }
        }

        private long value() {
            return value;
        }
    }

    @PreDestroy
    void shutdown() {
        executor.shutdownNow();
    }
}
