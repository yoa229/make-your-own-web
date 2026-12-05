package com.loom.agent.controller;

import com.loom.agent.dto.AgentDtos;
import com.loom.agent.model.ChatSession;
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

    public SessionController(AuthService authService, SessionService sessions, RunService runService) {
        this.authService = authService;
        this.sessions = sessions;
        this.runService = runService;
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
        return ApiResponse.ok(AgentDtos.SessionView.of(session, sessions.history(id)));
    }

    @PatchMapping("/{id}")
    public ApiResponse<AgentDtos.SessionView> update(
            @PathVariable String id,
            @Valid @RequestBody AgentDtos.UpdateSessionRequest body
    ) {
        User user = authService.requireCurrent();
        ChatSession session = sessions.updateConfig(
                user.getId(), id, body.agentId(), body.modelId(), body.systemPrompt());
        return ApiResponse.ok(AgentDtos.SessionView.of(session, sessions.history(id)));
    }

    /** 发送一条消息，流式返回。 */
    @PostMapping(value = "/{id}/messages", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter send(
            @PathVariable String id,
            @Valid @RequestBody AgentDtos.SendMessageRequest body
    ) {
        User user = authService.requireCurrent();
        return runService.run(user, id, body.content());
    }

    /** 取消正在运行的任务 */
    @PostMapping("/{id}/cancel")
    public ApiResponse<AgentDtos.CancelResponse> cancel(@PathVariable String id) {
        User user = authService.requireCurrent();
        return ApiResponse.ok(new AgentDtos.CancelResponse(
                runService.cancel(user.getId(), id)));
    }
}
