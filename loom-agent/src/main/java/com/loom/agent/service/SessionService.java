package com.loom.agent.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.loom.agent.model.ChatMessage;
import com.loom.agent.model.ChatSession;
import com.loom.agent.model.RunStatus;
import com.loom.agent.model.ToolEvent;
import com.loom.agent.repository.MessageMapper;
import com.loom.agent.repository.SessionMapper;
import com.loom.common.api.BizException;
import com.loom.common.api.ErrorCode;
import com.loom.common.util.IdGen;
import com.loom.common.util.Timestamps;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;

/**
 * 会话与消息。
 *
 * <p>会话的 {@code status} 同时充当<b>运行互斥凭据</b>：只有非 {@code RUNNING} 才允许开始新一轮。
 *
 * <h3>持久层</h3>
 * 只有 {@link ChatSession} / {@link ChatMessage} 两个实体 + {@link SessionMapper} /
 * {@link MessageMapper} 两个空接口。迁移前按会话分文件的 {@code MessageStore} 已经没有了：
 * 会话内的顺序由 {@code seq} 列 + 唯一键 {@code (session_id, seq)} 保证。
 *
 * <h3>"校验 + 写入"的事务边界</h3>
 * 迁移前这些动作在 {@code repository.locked()} 里完成（进程内互斥 + 原子）。
 * 现在改成 Service 方法上的 {@link Transactional}：互斥凭据是库里的 {@code status}，
 * 校验和写入在同一个事务里，多实例下也不会出现"两个请求同时通过互斥检查"还都写进库的情况。
 */
@Service
public class SessionService {

    private static final Logger log = LoggerFactory.getLogger(SessionService.class);

    private final SessionMapper sessions;
    private final MessageMapper messages;
    private final CatalogService catalog;

    public SessionService(SessionMapper sessions, MessageMapper messages, CatalogService catalog) {
        this.sessions = sessions;
        this.messages = messages;
        this.catalog = catalog;
    }

    // ------------------------------------------------------------ 创建与查询

    @Transactional
    public ChatSession create(
            String siteId, String ownerId, String title,
            String agentId, String modelId, String systemPrompt
    ) {
        catalog.validate(agentId, modelId, ownerId);
        ChatSession session = new ChatSession();
        session.setId(IdGen.of("ses"));
        session.setSiteId(siteId);
        session.setOwnerId(ownerId);
        session.setTitle(title);
        session.setAgentId(agentId);
        session.setModelId(modelId);
        session.setSystemPrompt(systemPrompt == null ? "" : systemPrompt);
        session.setStatus(RunStatus.IDLE);
        sessions.insert(session);
        return session;
    }

    public List<ChatSession> listOwned(String ownerId) {
        return findByOwner(ownerId).stream()
                .sorted(Comparator.comparing(ChatSession::getUpdatedAt).reversed())
                .toList();
    }

    /** 某用户的全部会话（不加排序，给上层自己排） */
    public List<ChatSession> findByOwner(String ownerId) {
        if (ownerId == null || ownerId.isBlank()) {
            return List.of();
        }
        return sessions.selectList(new LambdaQueryWrapper<ChatSession>()
                .eq(ChatSession::getOwnerId, ownerId));
    }

    public List<ChatSession> findAll() {
        return sessions.selectList(new LambdaQueryWrapper<ChatSession>()
                .orderByAsc(ChatSession::getCreatedAt)
                .orderByAsc(ChatSession::getId));
    }

    public Optional<ChatSession> findById(String sessionId) {
        if (sessionId == null || sessionId.isBlank()) {
            return Optional.empty();
        }
        return Optional.ofNullable(sessions.selectById(sessionId));
    }

    public Optional<ChatSession> findOwned(String ownerId, String sessionId) {
        return findById(sessionId).filter(session -> session.getOwnerId().equals(ownerId));
    }

    public ChatSession requireOwned(String ownerId, String sessionId) {
        return findOwned(ownerId, sessionId)
                .orElseThrow(() -> new BizException(ErrorCode.SESSION_NOT_FOUND));
    }

    public ChatSession requireById(String sessionId) {
        return findById(sessionId)
                .orElseThrow(() -> new BizException(ErrorCode.SESSION_NOT_FOUND));
    }

    /** 会话消息，按 {@code seq} 升序 */
    public List<ChatMessage> history(String sessionId) {
        if (sessionId == null || sessionId.isBlank()) {
            return List.of();
        }
        return messages.selectList(new LambdaQueryWrapper<ChatMessage>()
                .eq(ChatMessage::getSessionId, sessionId)
                .orderByAsc(ChatMessage::getSeq)
                .orderByAsc(ChatMessage::getId));
    }

    // ------------------------------------------------------------ 配置

    public ChatSession updateConfig(
            String ownerId, String sessionId,
            String agentId, String modelId, String systemPrompt
    ) {
        ChatSession session = requireOwned(ownerId, sessionId);
        if (session.getStatus() == RunStatus.RUNNING) {
            throw new BizException(ErrorCode.RUN_ALREADY_ACTIVE, "Agent 正在工作，先取消再切换");
        }
        String nextAgent = agentId != null && !agentId.isBlank() ? agentId : session.getAgentId();
        String nextModel = modelId != null && !modelId.isBlank() ? modelId : session.getModelId();
        catalog.validate(nextAgent, nextModel, ownerId);
        session.setAgentId(nextAgent);
        session.setModelId(nextModel);
        if (systemPrompt != null) {
            session.setSystemPrompt(systemPrompt);
        }
        session.setUpdatedAt(Timestamps.now());
        sessions.updateById(session);
        return session;
    }

    // ------------------------------------------------------------ 运行生命周期

    /**
     * 目录变更后的会话改派（{@link SessionCatalogMigration} 用）：
     * 只改引擎/模型引用，不做组合校验 —— 改派的正是"原本不合法"的那些会话。
     */
    public ChatSession reassign(String sessionId, String agentId, String modelId) {
        ChatSession session = requireById(sessionId);
        session.setAgentId(agentId);
        session.setModelId(modelId);
        session.setUpdatedAt(Timestamps.now());
        sessions.updateById(session);
        return session;
    }

    /**
     * 开始一轮：鉴权 → 互斥检查 → 落一条用户消息 → 置 RUNNING。
     *
     * <p>{@code @Transactional} 让"检查 status + 写消息 + 改状态"成为一个原子动作：
     * 两个并发请求不会同时通过互斥检查。
     */
    @Transactional
    public ChatSession beginRun(String ownerId, String sessionId, String content) {
        ChatSession session = requireOwned(ownerId, sessionId);
        if (session.getStatus() == RunStatus.RUNNING) {
            throw new BizException(ErrorCode.RUN_ALREADY_ACTIVE);
        }
        catalog.validate(session.getAgentId(), session.getModelId(), session.getOwnerId());
        appendMessage(sessionId, ChatMessage.ROLE_USER, content, List.of());
        session.setStatus(RunStatus.RUNNING);
        session.setUpdatedAt(Timestamps.now());
        sessions.updateById(session);
        return session;
    }

    /** 运行成功收尾：追加 assistant 消息并累计用量 */    @Transactional
    public ChatSession finishRun(
            String sessionId, String reply, List<ToolEvent> events, int tokenDelta
    ) {
        ChatSession session = requireById(sessionId);
        appendMessage(sessionId, ChatMessage.ROLE_ASSISTANT, reply, events);
        session.setStatus(RunStatus.DONE);
        session.setTokens(session.getTokens() + Math.max(0, tokenDelta));
        session.setContextUsed(Math.min(96, session.getContextUsed() + 7));
        session.setUpdatedAt(Timestamps.now());
        sessions.updateById(session);
        return session;
    }

    public void markError(String sessionId) {
        findById(sessionId).ifPresent(session -> {
            session.setStatus(RunStatus.ERROR);
            session.setUpdatedAt(Timestamps.now());
            sessions.updateById(session);
        });
    }

    public void markIdle(String sessionId) {
        findById(sessionId).ifPresent(session -> {
            session.setStatus(RunStatus.IDLE);
            session.setUpdatedAt(Timestamps.now());
            sessions.updateById(session);
        });
    }

    /**
     * 追加一条消息，序号取会话内的下一个可用值。
     *
     * <p>并发下若两个请求读到同一个 {@code seq}，库上的
     * {@code uk_messages_session_seq} 会让其中一个失败 —— 这是有意的：
     * 消息顺序错了比写失败更难查。
     */
    public ChatMessage appendMessage(
            String sessionId, String role, String content, List<ToolEvent> events
    ) {
        ChatMessage message = new ChatMessage();
        message.setId(IdGen.of("m"));
        message.setSessionId(sessionId);
        message.setSeq(nextSeq(sessionId));
        message.setRole(role);
        message.setContent(content == null ? "" : content);
        message.setEvents(events == null ? List.of() : List.copyOf(events));
        messages.insert(message);
        return message;
    }

    private int nextSeq(String sessionId) {
        ChatMessage last = messages.selectOne(new LambdaQueryWrapper<ChatMessage>()
                .eq(ChatMessage::getSessionId, sessionId)
                .orderByDesc(ChatMessage::getSeq)
                .last("LIMIT 1"));
        return last == null ? 1 : last.getSeq() + 1;
    }

    // ------------------------------------------------------------ 统计

    public long countByOwner(String ownerId) {
        if (ownerId == null || ownerId.isBlank()) {
            return 0L;
        }
        Long count = sessions.selectCount(
                new LambdaQueryWrapper<ChatSession>().eq(ChatSession::getOwnerId, ownerId));
        return count == null ? 0L : count;
    }

    public long countAll() {
        Long count = sessions.selectCount(null);
        return count == null ? 0L : count;
    }

    /**
     * 某个时刻之后有对话活动的用户 id（去重）。
     *
     * <p>用来算"今天有多少活跃用户"。按 {@code sessions.updated_at} 判断 ——
     * 每次发消息都会更新会话，所以它比"登录时间"更能反映人是不是真的在用。
     *
     * <p>用 {@code SELECT DISTINCT owner_id} 让数据库去重，不要把会话全查出来再在内存里去重。
     */
    public List<String> findActiveOwnerIds(Instant since) {
        if (since == null) {
            return List.of();
        }
        return sessions.selectObjs(new com.baomidou.mybatisplus.core.conditions.query.QueryWrapper<ChatSession>()
                        .select("DISTINCT owner_id")
                        .ge("updated_at", since))
                .stream()
                .filter(java.util.Objects::nonNull)
                .map(Object::toString)
                .toList();
    }

    /** 引用某引擎的会话（管理端删除引擎前的引用检查） */
    public List<ChatSession> findByAgent(String agentId) {
        if (agentId == null || agentId.isBlank()) {
            return List.of();
        }
        return sessions.selectList(new LambdaQueryWrapper<ChatSession>()
                .eq(ChatSession::getAgentId, agentId));
    }

    public long countByAgent(String agentId) {
        if (agentId == null || agentId.isBlank()) {
            return 0L;
        }
        Long count = sessions.selectCount(
                new LambdaQueryWrapper<ChatSession>().eq(ChatSession::getAgentId, agentId));
        return count == null ? 0L : count;
    }

    /** 引用某模型的会话（管理端删除模型前的引用检查） */
    public List<ChatSession> findByModel(String modelId) {
        if (modelId == null || modelId.isBlank()) {
            return List.of();
        }
        return sessions.selectList(new LambdaQueryWrapper<ChatSession>()
                .eq(ChatSession::getModelId, modelId));
    }

    public long countByModel(String modelId) {
        if (modelId == null || modelId.isBlank()) {
            return 0L;
        }
        Long count = sessions.selectCount(
                new LambdaQueryWrapper<ChatSession>().eq(ChatSession::getModelId, modelId));
        return count == null ? 0L : count;
    }

    /** 站点最早的会话（= 该站点的主会话） */
    public Optional<ChatSession> findMainSessionOfSite(String siteId) {
        if (siteId == null || siteId.isBlank()) {
            return Optional.empty();
        }
        return sessions.selectList(new LambdaQueryWrapper<ChatSession>()
                        .eq(ChatSession::getSiteId, siteId)
                        .orderByAsc(ChatSession::getCreatedAt)
                        .orderByAsc(ChatSession::getId))
                .stream()
                .findFirst();
    }

    public void logRunSummary(String sessionId, int events, int tokenDelta) {
        log.info("[agent] 会话 {} 运行结束：{} 个工具事件，{} tokens", sessionId, events, tokenDelta);
    }
}
