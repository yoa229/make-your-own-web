package com.loom.service;

import com.loom.domain.ChatMessage;
import com.loom.domain.ChatSession;
import com.loom.domain.Site;
import com.loom.domain.UserAccount;
import com.loom.dto.Dtos;
import com.loom.repo.ChatMessageRepository;
import com.loom.repo.ChatSessionRepository;
import com.loom.web.ApiErrorException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

@Service
public class SessionService {
    private final ChatSessionRepository sessions;
    private final ChatMessageRepository messages;
    private final CatalogService catalog;
    private final ViewService views;

    public SessionService(
            ChatSessionRepository sessions, ChatMessageRepository messages,
            CatalogService catalog, ViewService views
    ) {
        this.sessions = sessions;
        this.messages = messages;
        this.catalog = catalog;
        this.views = views;
    }

    @Transactional(readOnly = true)
    public List<Dtos.SessionView> list(UserAccount owner) {
        return sessions.findByOwnerIdOrderByUpdatedAtDesc(owner.getId())
                .stream().map(views::session).toList();
    }

    @Transactional(readOnly = true)
    public Dtos.SessionView get(UserAccount owner, String sessionId) {
        return views.session(owned(owner, sessionId));
    }

    @Transactional
    public Dtos.SessionView configure(UserAccount owner, String sessionId, Dtos.UpdateSessionRequest request) {
        ChatSession session = owned(owner, sessionId);
        if (session.getStatus() == ChatSession.SessionStatus.RUNNING) {
            throw new ApiErrorException(HttpStatus.CONFLICT, "RUN_ALREADY_ACTIVE", "Agent 正在工作，先停止再切换");
        }
        if (request.agentId() != null) session.setAgentId(request.agentId());
        if (request.modelId() != null) session.setModelId(request.modelId());
        catalog.validate(session.getAgentId(), session.getModelId());
        if (request.systemPrompt() != null) session.setSystemPrompt(request.systemPrompt());
        session.setUpdatedAt(Instant.now());
        sessions.save(session);
        return views.session(session);
    }

    @Transactional
    public ChatSession beginRun(UserAccount owner, String sessionId, String content) {
        ChatSession session = owned(owner, sessionId);
        if (session.getStatus() == ChatSession.SessionStatus.RUNNING) {
            throw new ApiErrorException(HttpStatus.CONFLICT, "RUN_ALREADY_ACTIVE", "上一轮还在工作");
        }
        int seq = messages.findTopBySessionIdOrderBySeqDesc(sessionId).map(m -> m.getSeq() + 1).orElse(1);
        ChatMessage message = new ChatMessage();
        message.setId("m_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12));
        message.setSession(session);
        message.setSeq(seq);
        message.setRole("user");
        message.setContent(content);
        messages.save(message);
        session.setStatus(ChatSession.SessionStatus.RUNNING);
        session.setUpdatedAt(Instant.now());
        sessions.save(session);
        return session;
    }

    @Transactional(readOnly = true)
    public ChatSession owned(UserAccount owner, String sessionId) {
        ChatSession session = sessions.findByIdAndOwnerId(sessionId, owner.getId())
                .orElseThrow(() -> new ApiErrorException(HttpStatus.NOT_FOUND, "SESSION_NOT_FOUND", "会话不存在"));
        return session;
    }

    @Transactional
    public void appendAssistant(ChatSession session, String content, String eventsJson, int tokenDelta) {
        int seq = messages.findTopBySessionIdOrderBySeqDesc(session.getId()).map(m -> m.getSeq() + 1).orElse(1);
        ChatMessage message = new ChatMessage();
        message.setId("m_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12));
        message.setSession(session);
        message.setSeq(seq);
        message.setRole("assistant");
        message.setContent(content);
        message.setEventsJson(eventsJson);
        messages.save(message);
        session.setStatus(ChatSession.SessionStatus.DONE);
        session.setTokens(session.getTokens() + tokenDelta);
        session.setContextUsed(Math.min(96, session.getContextUsed() + 7));
        session.setUpdatedAt(Instant.now());
        sessions.save(session);
        Site site = session.getSite();
        site.setUpdatedAt(Instant.now());
    }
}
