package com.loom.agent.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.loom.agent.model.Attachment;
import com.loom.agent.model.AttachmentFile;
import com.loom.agent.model.ChatMessage;
import com.loom.agent.model.ChatSession;
import com.loom.agent.model.ModelDef;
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
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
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
    private final AttachmentService attachments;

    public SessionService(
            SessionMapper sessions, MessageMapper messages, CatalogService catalog,
            AttachmentService attachments
    ) {
        this.sessions = sessions;
        this.messages = messages;
        this.catalog = catalog;
        this.attachments = attachments;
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

    /**
     * 某用户的会话，<b>最近更新的在前</b>，最多 {@code limit} 条。
     *
     * <p>给管理端的「这个用户的会话」用：那里不分页（一个用户通常几十个会话），
     * 但<b>必须有上限</b> —— 否则一个刷了几千个会话的号会把整张表拉进内存再发给浏览器。
     * 排序与截断都落在 SQL 里（{@code ORDER BY updated_at DESC} + {@code LIMIT}）。
     *
     * <p>{@code limit} 只接受调用方传进来的常量，不来自请求参数：
     * 它被直接拼进 {@code LIMIT}（MyBatis-Plus 的 {@code last()} 是原样拼接），
     * 所以这里同时挡住 {@code <= 0} 与非正数，避免把"用户输入"变成 SQL 片段。
     */
    public List<ChatSession> findByOwnerNewestFirst(String ownerId, int limit) {
        if (ownerId == null || ownerId.isBlank() || limit <= 0) {
            return List.of();
        }
        return sessions.selectList(new LambdaQueryWrapper<ChatSession>()
                .eq(ChatSession::getOwnerId, ownerId)
                .orderByDesc(ChatSession::getUpdatedAt)
                .orderByDesc(ChatSession::getId)
                .last("LIMIT " + limit));
    }

    /**
     * 一批会话各自有多少条消息（管理端的会话列表用）。
     *
     * <p>一次 {@code GROUP BY session_id}，而不是逐会话 {@code COUNT(*)}：
     * 管理台一屏最多 200 个会话，逐个 count 就是 200 次数据库往返。
     *
     * <p>返回的 Map 里<b>没有</b>的键表示该会话一条消息都没有（正常情况：
     * 站点建好了但用户还没说过第一句话），调用方按 0 处理。
     *
     * <p>取列名时同时认 {@code sid} 与 {@code SID}：{@code selectMaps} 拿回来的是
     * JDBC 的列标签，而列标签的大小写取决于驱动 —— 这跟
     * {@code map-underscore-to-camel-case} 无关（那条规则只作用于实体映射）。
     */
    public Map<String, Long> countMessagesBySession(Collection<String> sessionIds) {
        if (sessionIds == null || sessionIds.isEmpty()) {
            return Map.of();
        }
        List<Map<String, Object>> rows = messages.selectMaps(
                new com.baomidou.mybatisplus.core.conditions.query.QueryWrapper<ChatMessage>()
                        .select("session_id AS sid", "COUNT(*) AS cnt")
                        .in("session_id", sessionIds)
                        .groupBy("session_id"));
        Map<String, Long> counts = new HashMap<>();
        for (Map<String, Object> row : rows) {
            Object sessionId = label(row, "sid");
            Object count = label(row, "cnt");
            if (sessionId != null && count instanceof Number number) {
                counts.put(sessionId.toString(), number.longValue());
            }
        }
        return counts;
    }

    /** 取一行 {@code selectMaps} 结果里的列（大小写两种写法都认） */
    private static Object label(Map<String, Object> row, String column) {
        Object value = row.get(column);
        return value != null ? value : row.get(column.toUpperCase(java.util.Locale.ROOT));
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
        return beginRun(ownerId, sessionId, content, List.of()).session();
    }

    /**
     * 带图片的一轮：在上面那三步之外，还要<b>校验并绑定</b>这一轮的附件。
     *
     * <h3>为什么绑定必须和"写消息"在同一个事务里</h3>
     * 图片是"先上传、后发送"两步走的（见 {@code AttachmentService}）。如果绑定独立成一个事务，
     * 就会出现两种脏状态：
     * <ul>
     *   <li>消息写进去了、绑定失败 → 界面上那条消息没有图，用户以为图丢了；</li>
     *   <li>绑定成功、消息写失败（例如 {@code (session_id, seq)} 撞车）→ 图片挂到一条
     *       不存在的消息上，从此既发不出去也删不掉。</li>
     * </ul>
     * 放进同一个事务，要么两张表一起成立，要么一起撤销。
     *
     * <h3>三条校验的顺序是有讲究的</h3>
     * <ol>
     *   <li>{@code catalog.validate}：引擎 + 模型的组合本身成不成立（协议有没有交集）；</li>
     *   <li><b>模型支不支持识图</b>：{@code 40017 MODEL_NO_VISION}。这一条必须<b>先于</b>
     *       附件校验 —— 它是"换个模型就能继续"的用户级决定，而附件 id 有问题是客户端的锅。
     *       把后者先说出口，用户会先去删图再加回来，然后才发现白折腾；</li>
     *   <li>附件归属 / 数量 / 是否已发过。</li>
     * </ol>
     *
     * @param attachmentIds 这一轮要带的附件 id（可为空 = 纯文字一轮）
     * @return 会话本体 + 这一轮真正要发出去的图片
     * @throws BizException {@link ErrorCode#MODEL_NO_VISION} 模型不支持识图但带了图
     */
    @Transactional
    public BeginRun beginRun(
            String ownerId, String sessionId, String content, List<String> attachmentIds
    ) {
        ChatSession session = requireOwned(ownerId, sessionId);
        if (session.getStatus() == RunStatus.RUNNING) {
            throw new BizException(ErrorCode.RUN_ALREADY_ACTIVE);
        }
        catalog.validate(session.getAgentId(), session.getModelId(), session.getOwnerId());

        boolean wantsImages = attachmentIds != null && !attachmentIds.isEmpty();
        if (wantsImages) {
            ModelDef model = catalog.requireModel(session.getModelId());
            if (!model.isSupportsVision()) {
                // 明确拒绝，不静默丢图：用户传图是明确的意图，把它吞掉会让模型答非所问，
                // 而用户完全不知道图片根本没送到 —— 那种"看起来成功了"的失败最难排查。
                throw new BizException(ErrorCode.MODEL_NO_VISION,
                        "模型「" + model.getName() + "」不支持识图，换一个支持识图的模型，或者去掉图片");
            }
        }

        // 校验"这些图属于这个会话、还没发过、不超过 4 张"，并按用户给的顺序排好
        List<Attachment> rows = attachments.requireBindable(sessionId, attachmentIds);

        ChatMessage message = appendMessage(sessionId, ChatMessage.ROLE_USER, content, List.of());
        attachments.bindToMessage(message.getId(), rows);

        session.setStatus(RunStatus.RUNNING);
        session.setUpdatedAt(Timestamps.now());
        sessions.updateById(session);
        return new BeginRun(session, attachments.filesOf(rows));
    }

    /**
     * 一轮的开始状态：会话 + 这一轮的图片。
     *
     * <p>图片是<b>句柄</b>（路径 + mime），不是 base64 —— 见 {@code AttachmentFile}。
     *
     * @param session 已经在 RUNNING 的会话
     * @param images  这一轮要发给模型的图片；空 = 纯文字一轮
     */
    public record BeginRun(ChatSession session, List<AttachmentFile> images) {

        public BeginRun {
            images = images == null ? List.of() : List.copyOf(images);
        }

        public boolean hasImages() {
            return !images.isEmpty();
        }
    }

    /**
     * 运行成功收尾：追加 assistant 消息并累计用量。
     *
     * <p><b>不改 {@code context_used}</b>：它是"最近一次模型调用的 token 数"，
     * 由 {@link #recordContextUsed} 单独写（运行被取消 / 失败时同样要写 ——
     * 那一轮花的 token 已经花掉了，只是没有 assistant 消息可落）。
     * 这里曾经是 {@code min(96, contextUsed + 7)}，纯装饰值，已删除。
     */
    @Transactional
    public ChatSession finishRun(
            String sessionId, String reply, List<ToolEvent> events, int tokenDelta
    ) {
        ChatSession session = requireById(sessionId);
        appendMessage(sessionId, ChatMessage.ROLE_ASSISTANT, reply, events);
        session.setStatus(RunStatus.DONE);
        session.setTokens(session.getTokens() + Math.max(0, tokenDelta));
        session.setUpdatedAt(Timestamps.now());
        sessions.updateById(session);
        return session;
    }

    /**
     * 落库上下文占用：<b>最近一次模型调用的 token 数</b>（输入 + 输出）。
     *
     * <p>一轮运行里每一个模型循环都可能更新这个值（越靠后越新），
     * 所以由调用方（{@code RunService}）在收尾时把<b>最后一次</b>报上来，
     * 而不是在这里累加 —— 累加出来的是额度（{@code tokens}），不是占用。
     *
     * <p>{@code tokens <= 0}（这一轮没拿到上游 usage）时什么都不做：
     * 把上一次的真实值擦成 0 是错的，那会让界面从"用了 8% 上下文"跳回 0%。
     */
    public void recordContextUsed(String sessionId, int tokens) {
        if (tokens <= 0 || sessionId == null || sessionId.isBlank()) {
            return;
        }
        findById(sessionId).ifPresent(session -> {
            session.setContextUsed(tokens);
            session.setUpdatedAt(Timestamps.now());
            sessions.updateById(session);
        });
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

    /**
     * 某站点的全部会话，<b>最近更新的在前</b>。
     *
     * <p>一个站点可以有多个会话（它们共用同一个工作目录），所以站点详情 / 铸造台的
     * 会话切换器要的是"这个站点下的会话"，不再是"我所有站点下的会话"。
     * 排序落在 SQL 里（{@code ORDER BY updated_at DESC}），不在内存里排 ——
     * 用户每发一句话都会更新 {@code updated_at}，"刚才动过的那个"必须排在最上面。
     */
    public List<ChatSession> findBySiteNewestFirst(String siteId) {
        if (siteId == null || siteId.isBlank()) {
            return List.of();
        }
        return sessions.selectList(new LambdaQueryWrapper<ChatSession>()
                .eq(ChatSession::getSiteId, siteId)
                .orderByDesc(ChatSession::getUpdatedAt)
                .orderByDesc(ChatSession::getId));
    }

    /** 某站点有几个会话（新会话的默认标题「第 N 次改动」靠它算） */
    public long countBySite(String siteId) {
        if (siteId == null || siteId.isBlank()) {
            return 0L;
        }
        Long count = sessions.selectCount(
                new LambdaQueryWrapper<ChatSession>().eq(ChatSession::getSiteId, siteId));
        return count == null ? 0L : count;
    }

    public void logRunSummary(String sessionId, int events, int tokenDelta) {
        log.info("[agent] 会话 {} 运行结束：{} 个工具事件，{} tokens", sessionId, events, tokenDelta);
    }
}
