package com.loom.site.service;

import com.loom.agent.dto.AgentDtos;
import com.loom.agent.model.ChatSession;
import com.loom.agent.service.RunRegistry;
import com.loom.agent.service.SessionService;
import com.loom.common.api.BizException;
import com.loom.common.api.ErrorCode;
import com.loom.site.dto.SiteDtos;
import com.loom.site.model.Site;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * 站点下的会话：开新的、列出来、看看这个站点现在被谁占着。
 *
 * <h3>为什么"一个站点多个会话"是安全的</h3>
 * 工作目录是按 {@code siteId} 解析的（{@code WorkspaceStore.publicDir(siteId)}），
 * 与会话无关 —— 所以多个会话天然面对同一个目录，这也正是用户要的（"换个话题继续说"）。
 * 代价是它们会同时写 {@code public/} 和同一个 {@code .git}，于是有了站点级的运行互斥：
 * 同一站点同一时刻只允许一个会话在跑（{@code RunRegistry#acquireSite}，冲突 409 {@code SITE_BUSY}）。
 *
 * <h3>为什么这里不复用 {@link SiteService#owned}</h3>
 * 那个方法把"别人的站点"报成 404（不泄漏存在性），用在读站点详情上是对的。
 * 但"给这个站点开会话 / 看它的会话"是<b>对别人的站点动念头</b>的动作，
 * 作者应该拿到明确的 403，而不是一个让人以为 id 打错了的 404。
 * 已删除 / 不存在的站点仍然是 404 —— 那种情况下"是不是你的"没有意义。
 */
@Service
public class SiteSessionService {

    private static final Logger log = LoggerFactory.getLogger(SiteSessionService.class);

    private final SiteService sites;
    private final SessionService sessions;
    private final RunRegistry runs;

    public SiteSessionService(SiteService sites, SessionService sessions, RunRegistry runs) {
        this.sites = sites;
        this.sessions = sessions;
        this.runs = runs;
    }

    // ------------------------------------------------------------ 新建

    /**
     * 给已有站点新建一个会话（{@code POST /api/sites/{id}/sessions}）。
     *
     * <p>三件刻意不做的事：
     * <ul>
     *   <li><b>不改 {@code sites.main_session_id}</b> —— 那是"这个站点从哪儿开始的"，
     *       新建会话不该篡改历史；</li>
     *   <li><b>不重新初始化工作区</b> —— 新会话面对的就是原来的目录与 Git 历史，
     *       这正是"多个会话同一个工作目录"的含义；</li>
     *   <li><b>不落任何消息</b> —— 空会话就该是空的，第一句话由用户说。</li>
     * </ul>
     *
     * @param title 会话标题；空白时按"这个站点的第几个会话"生成，例如「第 2 次改动」
     */
    public AgentDtos.SessionView create(String ownerId, String siteId, String title) {
        Site site = requireOwner(ownerId, siteId);
        // 引擎 / 模型 / 系统提示词一律继承主会话：同一个站点、同一个目录，换一套配置没有意义
        ChatSession template = templateSession(site);
        String nextTitle = autoTitle(title, sessions.countBySite(siteId) + 1);

        ChatSession created = sessions.create(
                site.getId(), ownerId, nextTitle,
                template.getAgentId(), template.getModelId(), template.getSystemPrompt());
        log.info("[site] 站点 {} 新建会话 {}（标题：{}，继承引擎 {} / 模型 {}）",
                siteId, created.getId(), nextTitle, created.getAgentId(), created.getModelId());
        return AgentDtos.SessionView.of(created);
    }

    /**
     * 标题：用户给了就用用户给的（去掉首尾空白），没给就按序号起一个。
     *
     * <p>「第 N 次改动」里的 N 是<b>这个站点已有的会话数 + 1</b>：
     * 主会话是「第 1 次」，第一次新建就是「第 2 次改动」。
     */
    static String autoTitle(String title, long ordinal) {
        if (title != null && !title.isBlank()) {
            return title.trim();
        }
        return "第 " + ordinal + " 次改动";
    }

    /**
     * 新会话继承谁的引擎 / 模型 / 系统提示词。
     *
     * <p>顺序：站点的主会话 → 这个站点最早的会话 → 最近更新的那个。
     * 三级兜底是因为 {@code main_session_id} 在历史数据里可能为空（迁移前建的站点），
     * 而"一个会话都没有"才是真正的异常 —— 那时站点还没有可以被继续的上下文，
     * 该回去走建站流程。
     */
    private ChatSession templateSession(Site site) {
        Optional<ChatSession> main = site.getMainSessionId() == null
                ? Optional.empty()
                : sessions.findById(site.getMainSessionId());
        return main
                .or(() -> sessions.findMainSessionOfSite(site.getId()))
                .or(() -> sessions.findBySiteNewestFirst(site.getId()).stream().findFirst())
                .orElseThrow(() -> new BizException(ErrorCode.SITE_NOT_READY,
                        "这个站点还没有会话，先在建站流程里生成第一版"));
    }

    // ------------------------------------------------------------ 列表

    /**
     * 站点下的会话，<b>最近更新的在前</b>（{@code GET /api/sites/{id}/sessions}）。
     *
     * <p>{@code running} / {@code main} / {@code messageCount} 都是<b>拼上去的事实</b>，
     * 不存库：运行状态只有注册表知道（进程重启后它自然是空的，那时也没有任何运行），
     * 消息条数走一次 {@code GROUP BY}（见 {@link SessionService#countMessagesBySession}），
     * 主会话就是 {@code sites.main_session_id} 那一行。
     */
    public List<SiteDtos.SiteSessionView> list(String ownerId, String siteId) {
        Site site = requireOwner(ownerId, siteId);
        List<ChatSession> all = sessions.findBySiteNewestFirst(siteId);
        if (all.isEmpty()) {
            return List.of();
        }
        Map<String, Long> counts = sessions.countMessagesBySession(
                all.stream().map(ChatSession::getId).toList());
        return all.stream()
                .map(session -> SiteDtos.SiteSessionView.of(
                        session,
                        counts.getOrDefault(session.getId(), 0L),
                        runs.isRunning(session.getId()),
                        Objects.equals(session.getId(), site.getMainSessionId())))
                .toList();
    }

    // ------------------------------------------------------------ 站点运行状态

    /**
     * 这个站点现在在跑什么（{@code GET /api/sites/{id}/run}）。
     *
     * <p>数据源是 {@link RunRegistry} 里的站点锁：一个站点最多被一个会话占着，
     * 所以这里不需要"挑一个"——占着的人就是答案。空闲时返回 {@link SiteDtos.SiteRunState#idle()}。
     */
    public SiteDtos.SiteRunState runState(String ownerId, String siteId) {
        requireOwner(ownerId, siteId);
        RunRegistry.SiteOccupancy occupancy = runs.siteOccupancy(siteId);
        if (occupancy == null) {
            return SiteDtos.SiteRunState.idle();
        }
        // 标题从库里取：注册表只知道会话 id。那一行恰好没了就给 null，不编一个标题
        String title = sessions.findById(occupancy.sessionId())
                .map(ChatSession::getTitle)
                .orElse(null);
        return new SiteDtos.SiteRunState(
                true,
                occupancy.sessionId(),
                title,
                occupancy.startedAt() == null ? null : occupancy.startedAt().toString(),
                occupancy.elapsedSeconds(),
                occupancy.phase());
    }

    // ------------------------------------------------------------ 鉴权

    /**
     * 站点存在（未删除）且归调用者所有。
     *
     * @throws BizException {@link ErrorCode#SITE_NOT_FOUND} 站点不存在或已被软删除
     * @throws BizException {@link ErrorCode#FORBIDDEN} 站点是别人的
     */
    private Site requireOwner(String ownerId, String siteId) {
        Site site = sites.requireById(siteId);
        if (!Objects.equals(site.getOwnerId(), ownerId)) {
            throw new BizException(ErrorCode.FORBIDDEN, "只能查看和创建自己站点的会话");
        }
        return site;
    }
}
