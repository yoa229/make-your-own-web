package com.loom.agent.service;

import com.loom.agent.adapter.AgentAdapter;
import com.loom.agent.adapter.AgentAdapterRegistry;
import com.loom.agent.adapter.EventSink;
import com.loom.agent.adapter.RunCancelledException;
import com.loom.agent.adapter.RunContext;
import com.loom.agent.dto.AgentDtos;
import com.loom.agent.model.AgentDef;
import com.loom.agent.model.AttachmentFile;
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
     *
     * <h3>两把锁，顺序固定</h3>
     * <ol>
     *   <li><b>站点锁</b>（{@link RunRegistry#acquireSite}）：同一站点的多个会话共用
     *       {@code workspaces/{siteId}/} 下的 {@code public/} 与 {@code .git}，
     *       同时跑就会互相覆盖产物、抢同一个 Git 索引 —— 冲突时 409 {@code SITE_BUSY}；</li>
     *   <li><b>会话锁</b>（{@code sessions.status}）：同一个会话不能同时跑两轮 ——
     *       冲突时仍然是 409 {@code RUN_ALREADY_ACTIVE}（口径不变）。</li>
     * </ol>
     * 站点锁先抢：抢到了才开始写库（落用户消息、置 RUNNING），
     * 于是"被别的会话占着"这件事<b>不会</b>在数据里留下半截痕迹。
     * 抢到之后任何一步失败（目录不合法、落库失败）都要在 {@code finally} 里还回去。
     */
    public SseEmitter run(User owner, String sessionId, String content) {
        return run(owner, sessionId, content, List.of());
    }

    /**
     * 开始一轮运行（带图片），立即返回 SSE 流。
     *
     * @param attachmentIds 这一轮要带的图片 id（可为空 = 纯文字一轮，行为与从前完全一致）
     */
    public SseEmitter run(User owner, String sessionId, String content, List<String> attachmentIds) {
        ChatSession owned = sessions.requireOwned(owner.getId(), sessionId);
        String siteId = owned.getSiteId();

        // 站点级互斥：先于"落用户消息"发生，失败时库里什么都没变
        RunRegistry.SiteOccupancy busy = registry.acquireSite(siteId, sessionId);
        if (busy != null) {
            if (sessionId.equals(busy.sessionId())) {
                // 占着它的就是自己 = 上一轮还在跑：保持原来的 40004 口径
                throw new BizException(ErrorCode.RUN_ALREADY_ACTIVE, busyMessage(sessionId));
            }
            throw new BizException(ErrorCode.SITE_BUSY, siteBusyMessage(busy));
        }

        boolean handedOver = false;
        try {
            ChatSession session;
            SessionService.BeginRun begin;
            // 同步段：会话级互斥检查 + 落用户消息 + 绑定图片 + 置 RUNNING
            //（失败直接抛给控制器的统一异常处理；事务在 SessionService.beginRun 上）
            try {
                begin = sessions.beginRun(owner.getId(), sessionId, content, attachmentIds);
                session = begin.session();
            } catch (BizException e) {
                if (e.errorCode() != ErrorCode.RUN_ALREADY_ACTIVE) {
                    throw e;
                }
                // 「上一轮还在跑」必须能自解释：多久了 / 在做什么 / 我现在能干什么。
                // 光说"请等它结束或先取消"等于让用户干等 —— 他连"取消"在哪儿都看不到。
                throw new BizException(ErrorCode.RUN_ALREADY_ACTIVE, busyMessage(sessionId));
            }

            AgentDef agent = catalog.requireAgent(session.getAgentId());
            ModelDef model = catalog.requireModel(session.getModelId());

            List<ChatMessage> history = sessions.history(sessionId);
            // 最后一条是本轮用户输入，从"历史"里剔除
            if (!history.isEmpty()) {
                history = history.subList(0, history.size() - 1);
            }
            List<ChatMessage> finalHistory = history;

            Path publicDir = workspace.publicDir(siteId);

            // 单次运行超时可调（app_settings 的 run-timeout-seconds），改完下一轮生效
            long timeoutMs = Math.max(30, settings.intValue(AppSetting.RUN_TIMEOUT_SECONDS)) * 1000L;
            SseEmitter emitter = new SseEmitter(timeoutMs);
            RunRegistry.ActiveRun active = registry.register(sessionId);
            // 初始阶段：适配器第一个 status 之前（排查 / 加载目录 / 起进程）也能说出"在干什么"，
            // 否则快照上的 phase 会空几百毫秒到几秒，界面只能显示一句干巴巴的"正在生成"
            active.phase("正在准备这一轮");

            // 超时由框架触发，这里把取消信号打给工作线程
            emitter.onTimeout(() -> timeout(sessionId));

            executor.submit(() -> execute(
                    emitter, active, session, agent, model, finalHistory, content, siteId, publicDir,
                    begin.images()));

            handedOver = true;
            return emitter;
        } finally {
            if (!handedOver) {
                // 运行还没交给工作线程就失败了：这把站点锁必须当场还回去，
                // 否则这个站点会永久停在「另一个会话正在运行」
                registry.releaseSite(siteId, sessionId);
            }
        }
    }

    /**
     * 运行超时（{@code SseEmitter} 的异步请求超时）。
     *
     * <p>超时不是一个独立的收尾分支：它先把取消信号打给工作线程，工作线程随即抛
     * {@code RunCancelledException} 走"运行已取消"的收尾 —— 站点锁与 {@code sessions.status}
     * 都在那条路的 {@code finally} 里归还。所以<b>超时 = 取消 + 一个 WARN 日志</b>，
     * 不必再写第三套收尾逻辑（写三套就一定会有一套忘了放锁）。
     *
     * <p>包级可见是为了让测试能直接驱动这个入口：{@code SseEmitter} 的超时回调只有
     * 真实的 servlet 异步请求才会触发，单测里没有那条路。
     */
    void timeout(String sessionId) {
        log.warn("[agent] 会话 {} 运行超时，已请求取消", sessionId);
        registry.cancel(sessionId);
    }

    /** 取消正在运行的任务；没有正在运行的任务时返回 false */
    public boolean cancel(String ownerId, String sessionId) {
        sessions.requireOwned(ownerId, sessionId);
        return registry.cancel(sessionId);
    }

    // ------------------------------------------------------------ 运行快照

    /**
     * 这一轮跑到哪儿了（{@code GET /api/sessions/{id}/run}）。
     *
     * <p>三种结果都由同一个返回值表达，前端不需要区分 404 与空状态：
     * <ul>
     *   <li>正在跑 → {@code running=true} + 阶段 / 已累积的正文、思考、工具事件；</li>
     *   <li>刚跑完 → {@code running=false} + 最终正文 / 失败原因（页面据此重新拉会话）；</li>
     *   <li>从没跑过 → {@code running=false} 且 {@code startedAt=null}（{@link AgentDtos.RunStateView#idle()}）。</li>
     * </ul>
     *
     * <p><b>别人的会话与不存在的会话一样，都是 404</b>：{@code requireOwned} 不区分
     * "没这个会话"和"不是你的" —— 区分了就等于告诉别人某个 id 是存在的。
     *
     * @throws BizException {@link ErrorCode#SESSION_NOT_FOUND} 会话不存在或不属于调用者
     */
    public AgentDtos.RunStateView runState(String ownerId, String sessionId) {
        sessions.requireOwned(ownerId, sessionId);
        RunRegistry.Snapshot snapshot = registry.latest(sessionId);
        if (snapshot == null) {
            return AgentDtos.RunStateView.idle();
        }
        return new AgentDtos.RunStateView(
                snapshot.running(),
                snapshot.startedAt() == null ? null : snapshot.startedAt().toString(),
                snapshot.elapsedSeconds(),
                snapshot.contextUsed(),
                snapshot.phase(),
                snapshot.text(),
                snapshot.thinking(),
                snapshot.tools().stream().map(AgentDtos.ToolEventView::of).toList(),
                snapshot.error());
    }

    /**
     * 请求停止正在跑的那一轮（{@code POST /api/sessions/{id}/run/cancel}）。
     *
     * <p>走 {@link RunRegistry#cancel}：置取消标志 + 中断工作线程，{@code CliAgentAdapter}
     * 的看门狗会在 200ms 内杀掉<b>整棵进程树</b>（harness 自己起的子进程也不放过）。
     * 所以这个接口只是"请求停止"，真正停下来要几秒 —— 前端接着轮询 {@code run} 直到
     * {@code running=false}。
     *
     * <p>不落 {@code audit_logs}：停掉自己发起的运行不是管理动作，记一行应用日志即可。
     *
     * @throws BizException {@link ErrorCode#SESSION_NOT_FOUND} 会话不存在或不属于调用者
     * @throws BizException {@link ErrorCode#RUN_NOT_ACTIVE} 当前没有正在运行的任务
     */
    public AgentDtos.CancelRunResponse cancelRun(String ownerId, String sessionId) {
        sessions.requireOwned(ownerId, sessionId);
        if (!registry.cancel(sessionId)) {
            throw new BizException(ErrorCode.RUN_NOT_ACTIVE);
        }
        log.info("[agent] 会话 {} 收到停止请求（owner={}），已通知工作线程终止整棵进程树",
                sessionId, ownerId);
        return new AgentDtos.CancelRunResponse(true, "已请求停止");
    }

    /**
     * 「上一轮还在跑」的自解释文案。
     *
     * <p>注册表里查不到（进程重启过、但库里的 {@code status} 还是 RUNNING）时退回一句
     * 不带上下文的提示 —— 编不出耗时，就不编。
     */
    private String busyMessage(String sessionId) {
        RunRegistry.Snapshot snapshot = registry.latest(sessionId);
        if (snapshot == null) {
            return ErrorCode.RUN_ALREADY_ACTIVE.defaultMessage() + "。";
        }
        String phase = snapshot.phase() == null || snapshot.phase().isBlank()
                ? "正在处理" : snapshot.phase();
        return "上一轮还在运行（已 " + snapshot.elapsedSeconds() + " 秒，当前：" + phase
                + "）。可以点「停止」先结束它，或者等它跑完。";
    }

    /**
     * 「这个站点正在另一个会话里运行」的自解释文案（409 {@code SITE_BUSY}）。
     *
     * <p>三件事必须都说出来，否则用户只能干等：
     * <b>是哪个会话</b>（站点可以有多个会话，不说就不知道该切到哪儿）、
     * <b>跑了多久</b>（判断"再等等"还是"去把它停掉"）、
     * <b>我现在能做什么</b>（等它结束，或者切过去停止）。
     *
     * <p>标题从库里取；那一行恰好没了（会话被删）就退回"另一个会话" —— 不编一个标题出来。
     */
    private String siteBusyMessage(RunRegistry.SiteOccupancy busy) {
        String title = sessions.findById(busy.sessionId())
                .map(ChatSession::getTitle)
                .filter(value -> value != null && !value.isBlank())
                .orElse("另一个会话");
        return "这个站点正在另一个会话里运行（会话「" + title + "」，已 " + busy.elapsedSeconds()
                + " 秒）。等它结束，或者切到那个会话去停止。";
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
            Path publicDir,
            List<AttachmentFile> images
    ) {
        String sessionId = session.getId();
        active.bind(Thread.currentThread());

        List<ToolEvent> events = new ArrayList<>();
        StringBuilder reply = new StringBuilder();
        ClientGone clientGone = new ClientGone();
        TokenTally tally = new TokenTally();
        AtomicInteger thinkingChars = new AtomicInteger();
        // 最近一次模型调用的 token 数（上下文占用）。与 tally 是两个量：
        // tally 是"这一轮一共花了多少"（累加），这里是"这一次调用看到/产出了多少"（覆盖）
        AtomicInteger contextUsed = new AtomicInteger();

        EventSink sse = new EventSink() {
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

            /**
             * 每一次模型调用的真实 usage（{@link com.loom.agent.adapter.EventSink#usage}）。
             *
             * <p>两件事同时发生，<b>不能混</b>：
             * <ul>
             *   <li>{@code tally} 累加 —— 平台额度要的是"这一轮花了多少"；</li>
             *   <li>{@code contextUsed} 覆盖 —— 上下文要的是"最近一次调用有多大"；</li>
             * </ul>
             * 顺手立刻推一条 {@code usage} 事件给浏览器：agent 循环一次就刷新一次上下文指示，
             * 不用等整轮跑完、页面重载会话才看见数字。
             */
            @Override
            public void usage(int totalTokens) {
                if (totalTokens <= 0) {
                    return;
                }
                tally.add(totalTokens);
                contextUsed.set(totalTokens);
                send(clientGone, emitter, "usage", Map.of("tokens", totalTokens));
            }
        };

        // 记录 + 转发：同一个事件既推给 SSE，也写进运行快照。
        // 用户切走页面时 SSE 会断，但快照不断 —— 他回来时靠它补齐现场。
        EventSink sink = new RecordingEventSink(sse, active);

        try {
            // 平台免费额度：必须在"可能花 token、可能写文件"之前判断。
            // 超了就抛 FREE_QUOTA_EXHAUSTED，适配器根本不会被调用 —— 一个文件都不会写。
            usage.ensureQuota(session.getOwnerId(), model, estimateTokens(history, content, ""));

            AgentAdapter adapter = adapters.resolve(agent, model, session.getOwnerId());
            SiteRunHook.SiteBrief brief = siteBrief(siteId);
            // contextUsed = 会话上一次调用花掉多少 token（上下文占用）。自研 loop 拿它
            // 和模型的 context_window 比，超过 60% 就把提示词里的历史/文件摘要进一步压缩
            RunContext context = new RunContext(
                    session.getOwnerId(), siteId,
                    brief == null ? null : brief.name(),
                    brief == null ? null : brief.category(),
                    publicDir, agent, model,
                    session.getSystemPrompt(), history, content,
                    session.getContextUsed(), active::isCancelled, images);

            log.info("[agent] 会话 {} 开始运行 agent={} model={} adapter={}",
                    sessionId, agent.getId(), model.getId(), adapter.id());
            adapter.run(context, sink);

            int tokenDelta = tally.value() > 0
                    ? (int) Math.min(Integer.MAX_VALUE, tally.value())
                    : estimateTokens(history, content, reply.toString());
            sessions.finishRun(sessionId, reply.toString(), events, tokenDelta);
            // 落到库里再发 done：浏览器收到 done 会立刻重拉会话，
            // 晚一步写就会出现"刚跑完，上下文显示还是上一轮的旧数字"
            persistContextUsed(sessionId, contextUsed);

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
            finishCancelled(emitter, active, clientGone, sessionId, contextUsed);

        } catch (BizException e) {
            // 业务性失败（最典型的是没有可用 Key）要原样把错误码带给前端，
            // 不能被下面的兜底 catch 洗成"运行失败"，否则用户看到的是一句没说清的话
            String reason = e.getMessage() == null ? e.errorCode().defaultMessage() : e.getMessage();
            // 先记到运行快照上：万一下面写库失败，切走又回来的用户仍然看得到失败原因
            active.fail(reason);
            log.warn("[agent] 会话 {} 无法运行: {}", sessionId, reason);
            markSession(sessionId, "标记为失败", () -> sessions.markError(sessionId));
            persistContextUsed(sessionId, contextUsed);
            notifySiteFailed(siteId, reason);
            send(clientGone, emitter, "error", Map.of(
                    "code", e.errorCode().code(),
                    "message", reason));
            emitter.complete();

        } catch (Exception e) {
            /*
             * 取消信号也可能走到这里，而不是 RunCancelledException：
             * 取消打的是线程中断。自研 loop 在两轮之间检查取消（直接抛
             * RunCancelledException），但一轮请求<b>正卡在 HTTP 上</b>时，
             * 模型客户端会把 InterruptedException 包成一次普通的调用失败。
             * 用户点的是停止，不是"运行失败" —— 必须按取消收尾，否则：
             *   1) 会话会停在 RUNNING（下一轮直接撞 40004「上一轮还在跑」）；
             *   2) 界面会把一次用户主动的停止显示成红色报错。
             */
            if (active.isCancelled()) {
                log.info("[agent] 会话 {} 的取消信号中断了模型调用，按「运行已取消」收尾", sessionId);
                finishCancelled(emitter, active, clientGone, sessionId, contextUsed);
                return;
            }
            // 兜底同理：不带中断标志才能写库（见 finishCancelled 的注释）
            Thread.interrupted();
            log.error("[agent] 会话 {} 运行失败", sessionId, e);
            String reason = e.getMessage() == null ? "运行失败" : e.getMessage();
            active.fail(reason);
            markSession(sessionId, "标记为失败", () -> sessions.markError(sessionId));
            persistContextUsed(sessionId, contextUsed);
            notifySiteFailed(siteId, reason);
            send(clientGone, emitter, "error", Map.of(
                    "code", ErrorCode.RUN_FAILED.code(),
                    "message", reason));
            emitter.complete();

        } finally {
            // 不管成功、失败还是被取消：已经花掉的 token 都要记账（放在 finally 里，
            // 是因为"模型返回了、但后面解析/落盘/发布失败"同样消耗了额度）
            recordUsage(session, model, tally.value());
            registry.remove(sessionId);
            // ★ 站点锁必须在**四种终态**（成功 / 失败 / 取消 / 超时）下都归还：
            // 漏一次，这个站点就再也跑不起来 —— 而界面上只会显示一句
            // 「这个站点正在另一个会话里运行」，没有任何人能自己解开它。
            // 超时也走这里：超时 = 取消信号 + 工作线程抛 RunCancelledException。
            registry.releaseSite(siteId, sessionId);
        }
    }

    /**
     * 「被取消」的统一收尾：清中断标志 → 快照写失败原因 → 会话置空闲 → 上下文落库 →
     * 推 {@code RUN_CANCELLED} 事件 → 关流。
     *
     * <p>为什么第一件事是 {@link Thread#interrupted()}：中断的就是这个工作线程，
     * 而带着中断标志写库会让 MySQL 驱动把连接判成 broken（实测 SQLSTATE 08S01），
     * 于是"把「运行已取消」推给前端"这一步会被跳过 —— 浏览器那边一直等到 emitter 超时，
     * 用户看到的是永远转圈的页面（正是停止功能要解决的问题）。
     *
     * <p>会话状态置 {@code IDLE} 而不是 {@code ERROR}：用户主动停下不是失败，
     * 而且必须是 IDLE —— 停在 RUNNING 会让下一轮直接撞上 40004。
     */
    private void finishCancelled(
            SseEmitter emitter, RunRegistry.ActiveRun active, ClientGone clientGone,
            String sessionId, AtomicInteger contextUsed
    ) {
        Thread.interrupted();
        active.fail(ErrorCode.RUN_CANCELLED.defaultMessage());
        markSession(sessionId, "标记为空闲", () -> sessions.markIdle(sessionId));
        // 被取消的这一轮也已经花掉了 prompt tokens：上下文照写，而且写在 error 事件之前
        persistContextUsed(sessionId, contextUsed);
        log.info("[agent] 会话 {} 运行已取消", sessionId);
        send(clientGone, emitter, "error", Map.of(
                "code", ErrorCode.RUN_CANCELLED.code(),
                "message", ErrorCode.RUN_CANCELLED.defaultMessage()));
        emitter.complete();
    }

    // ------------------------------------------------------------ 辅助

    /**
     * 收尾时改会话状态：<b>失败只打 WARN</b>。
     *
     * <p>为什么不能让它抛：这些调用在 {@code catch} 块里，而 catch 块后面还有
     * "把错误事件推给前端 + complete 掉 SSE" 两步。一次写库失败就会把那两步跳过，
     * 浏览器那边只能等到 emitter 超时 —— 用户看到的是一个永远转圈的页面。
     * 触发它的真实场景已经遇到过：取消时工作线程带着中断标志写库，
     * MySQL 驱动把连接判成 broken（SQLSTATE 08S01）。
     *
     * <p>何况会话状态只是一份"给人看的现状"：这一轮的结论（成功 / 取消 / 失败）
     * 已经由运行快照和 SSE 事件表达了，不该被一次写库拖成"什么都没发生"。
     */
    private void markSession(String sessionId, String what, Runnable action) {
        try {
            action.run();
        } catch (Exception e) {
            log.warn("[agent] 会话 {} {} 失败（运行已经结束，不影响这一轮的结论）：{}",
                    sessionId, what, e.getMessage());
        }
    }

    /**
     * 把「最近一次模型调用的 token 数」落库（{@code sessions.context_used}）。
     *
     * <p>三种结局都要写 —— 成功、失败、被取消的那一轮都真的花掉了 prompt tokens，
     * 界面上的"上下文"没有理由因为它失败了就缩回去。
     *
     * <p>调用点统一放在<b>终态 SSE 事件之前</b>：浏览器收到 {@code done} / {@code error}
     * 会立刻重拉会话，晚一步写就会渲染出一个"刚跑完、上下文还是上一轮旧值"的界面。
     * 写失败只记 WARN（见 {@link #markSession}）：它是展示值，不该让一次已经结束的运行
     * 变成"没发生过"。
     */
    private void persistContextUsed(String sessionId, AtomicInteger contextUsed) {
        markSession(sessionId, "记录上下文占用",
                () -> sessions.recordContextUsed(sessionId, contextUsed.get()));
    }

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
