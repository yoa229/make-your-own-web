package com.loom.agent.controller;

import com.loom.agent.dto.AgentDtos;
import com.loom.agent.model.Attachment;
import com.loom.agent.model.ChatMessage;
import com.loom.agent.model.ChatSession;
import com.loom.agent.service.AttachmentService;
import com.loom.agent.service.RunService;
import com.loom.agent.service.SessionService;
import com.loom.common.api.ApiResponse;
import com.loom.user.model.User;
import com.loom.user.service.AuthService;
import jakarta.validation.Valid;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.util.List;
import java.util.Map;

/**
 * 会话与对话。
 *
 * <p>{@code POST /api/sessions/{id}/messages} 返回 SSE 流：不是普通 JSON，前端要用
 * fetch + ReadableStream 解析（EventSource 只支持 GET，且带不了 CSRF 头）。
 */
@RestController
@RequestMapping("/api/sessions")
public class SessionController {

    private final AuthService authService;
    private final SessionService sessions;
    private final RunService runService;
    private final AttachmentService attachments;

    public SessionController(
            AuthService authService, SessionService sessions, RunService runService,
            AttachmentService attachments
    ) {
        this.authService = authService;
        this.sessions = sessions;
        this.runService = runService;
        this.attachments = attachments;
    }

    @GetMapping
    public ApiResponse<List<AgentDtos.SessionView>> list() {
        User user = authService.requireCurrent();
        return ApiResponse.ok(sessions.listOwned(user.getId()).stream()
                .map(AgentDtos.SessionView::of)
                .toList());
    }

    @GetMapping("/{id}")
    public ApiResponse<AgentDtos.SessionView> get(@PathVariable String id) {
        User user = authService.requireCurrent();
        ChatSession session = sessions.requireOwned(user.getId(), id);
        return ApiResponse.ok(AgentDtos.SessionView.of(session, sessions.history(id),
                imagesOf(id)));
    }

    @PatchMapping("/{id}")
    public ApiResponse<AgentDtos.SessionView> update(
            @PathVariable String id,
            @Valid @RequestBody AgentDtos.UpdateSessionRequest body
    ) {
        User user = authService.requireCurrent();
        ChatSession session = sessions.updateConfig(
                user.getId(), id, body.agentId(), body.modelId(), body.systemPrompt());
        return ApiResponse.ok(AgentDtos.SessionView.of(session, sessions.history(id),
                imagesOf(id)));
    }

    /**
     * 这个会话每条消息各带了哪些图（一次查询，不是逐条查）。
     *
     * <p>为什么不在 {@code history()} 里顺手做：那个方法属于"消息"，
     * 图片属于另一个聚合（{@code attachments} 表）。硬塞进去会让
     * {@code SessionService} 依赖附件模块的细节 —— 这里拼一下就够了。
     *
     * <p>★ 只有 {@code role=user} 的消息会有图。{@code assistant} 的图一律不发
     * （厂商对 assistant 带图直接 400），查询本身也只按 user 消息的 id 去捞。
     */
    private Map<String, List<Attachment>> imagesOf(String sessionId) {
        List<String> messageIds = sessions.history(sessionId).stream()
                .filter(message -> ChatMessage.ROLE_USER.equals(message.getRole()))
                .map(ChatMessage::getId)
                .toList();
        return attachments.byMessage(messageIds);
    }

    /** 发送一条消息，流式返回。 */
    @PostMapping(value = "/{id}/messages", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter send(
            @PathVariable String id,
            @Valid @RequestBody AgentDtos.SendMessageRequest body
    ) {
        User user = authService.requireCurrent();
        // attachmentIds 为空时走的还是同一条路径：beginRun 拿到空列表，
        // 落库的仍是一条普通文字消息 —— 没有附件的消息行为完全不变
        return runService.run(user, id, body.content(), body.attachmentIds());
    }

    /**
     * 这一轮跑到哪儿了（运行快照）。
     *
     * <p>SSE 流归页面组件所有：切到别的页面 → 组件卸载 → 流断开，服务端的运行却继续。
     * 这个接口让用户<b>回到页面时能补齐现场</b>（阶段 / 已累积的正文与思考 / 工具事件 /
     * 已跑多少秒），而不是对着一个空对话干等。
     *
     * <p>没有正在运行、也没有刚结束的快照时返回 200 + {@code running=false}
     * （<b>不是</b> 404）：前端拿它当"正常加载会话"的信号，少一种分支要处理。
     */
    @GetMapping("/{id}/run")
    public ApiResponse<AgentDtos.RunStateView> run(@PathVariable String id) {
        User user = authService.requireCurrent();
        return ApiResponse.ok(runService.runState(user.getId(), id));
    }

    /**
     * 请求停止正在跑的那一轮。
     *
     * <p>返回 200 只代表<b>请求已送出</b>：{@code RunRegistry.cancel} 置标志 + 中断工作线程，
     * {@code CliAgentAdapter} 的看门狗在 200ms 内杀掉整棵进程树 —— 真正停下来要几秒，
     * 所以前端接着轮询 {@link #run(String)} 直到 {@code running=false}。
     *
     * <p>没有在跑的任务时是 409（{@code 40015 RUN_NOT_ACTIVE}），不是静默成功：
     * 页面据此把手上的"运行中"状态清掉，而不是一直显示一个早已结束的进度条。
     */
    @PostMapping("/{id}/run/cancel")
    public ApiResponse<AgentDtos.CancelRunResponse> cancelRun(@PathVariable String id) {
        User user = authService.requireCurrent();
        return ApiResponse.ok(runService.cancelRun(user.getId(), id));
    }

    /**
     * 取消正在运行的任务（旧口径：{@code cancelled=false} 表示当时没有在跑）。
     *
     * <p>保留它是因为 README / 系统设计文档里写着这个路径；新前端一律走
     * {@link #cancelRun(String)} —— 那个在没有在跑时给 409，界面能直接说清"已经停了"。
     */
    @PostMapping("/{id}/cancel")
    public ApiResponse<AgentDtos.CancelResponse> cancel(@PathVariable String id) {
        User user = authService.requireCurrent();
        return ApiResponse.ok(new AgentDtos.CancelResponse(
                runService.cancel(user.getId(), id)));
    }
}
