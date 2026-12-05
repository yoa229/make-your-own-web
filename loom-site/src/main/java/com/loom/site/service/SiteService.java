package com.loom.site.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.loom.agent.model.ChatSession;
import com.loom.agent.service.CatalogService;
import com.loom.agent.service.SessionService;
import com.loom.common.api.BizException;
import com.loom.common.api.ErrorCode;
import com.loom.common.api.PageQuery;
import com.loom.common.api.PageResult;
import com.loom.common.util.IdGen;
import com.loom.common.util.SlugUtil;
import com.loom.common.util.Timestamps;
import com.loom.common.workspace.WorkspaceStore;
import com.loom.deploy.model.Deployment;
import com.loom.deploy.service.DeployService;
import com.loom.site.dto.SiteDtos;
import com.loom.site.model.Site;
import com.loom.site.model.SiteStatus;
import com.loom.site.repository.SiteMapper;
import com.loom.user.model.User;
import com.loom.user.service.UserService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * 站点的生命周期：创建、编辑、删除、发布、取消公开、强制下线。
 *
 * <p>这里集中了产品的核心业务规则：
 * <ul>
 *   <li>配额（默认 2 个）由服务端强制，并且"检查 + 占位"在<b>同一个事务</b>里完成；</li>
 *   <li>状态机是唯一权威，{@code PUBLISHED} 就等于"公开 + 已部署 + 可访问"；</li>
 *   <li>发布/撤除的实际文件操作交给部署模块，站点只管状态。</li>
 * </ul>
 *
 * <h3>持久层</h3>
 * 只有 {@link Site} 实体 + {@link SiteMapper} 空接口；迁移前的 {@code SiteRepository}
 * 已经拆掉，所有查询都写在下面（{@code LambdaQueryWrapper}）。
 *
 * <h3>"校验 + 写入"的事务边界</h3>
 * 迁移前的配额检查跑在 {@code repository.locked()} 里（进程内互斥 + 原子）。
 * 现在换成注入的 {@link TransactionTemplate}：只有"数配额 → 插入占位"这一小段进事务，
 * 建工作区、初始化 Git、建会话这些耗时动作留在事务外 ——
 * 否则一次建站会长时间占着一条数据库连接。
 *
 * <h3>建站不产出内容</h3>
 * 这里<b>不</b>生成初始页面、也<b>不</b>编副标题：站点的第一版必须由真实模型在
 * 用户说出第一句话之后产出。没有 Key 就是没 Key 的错误，不做假的兜底。
 */
@Service
public class SiteService {

    private static final Logger log = LoggerFactory.getLogger(SiteService.class);

    /** "最近在动"的窗口：24 小时 */
    private static final long ACTIVE_WINDOW_SECONDS = 86_400;

    /** 网站中心排序：最新公开（默认） */
    public static final String SORT_LATEST = "latest";

    /** 网站中心排序：最多访问（{@code hot} 是同一个意思的别名） */
    public static final String SORT_VISITS = "visits";

    /**
     * "最新"的排序口径：公开时间（没填就按创建时间）。
     *
     * <p>这是一个跨列表达式，{@code LambdaQueryWrapper} 表达不出来，
     * 所以在 {@link QueryWrapper} 里用原生列名 -- 排序仍然由数据库完成，
     * 不是把全表捞进内存再排。
     */
    private static final String ORDER_BY_LATEST = "coalesce(published_at, created_at)";

    private final SiteMapper sites;
    private final WorkspaceStore workspace;
    private final SiteVersionService versions;
    private final DeployService deploy;
    private final SessionService sessions;
    private final CatalogService catalog;
    private final UserService users;
    private final CategoryService categories;
    private final TransactionTemplate transactionTemplate;

    public SiteService(
            SiteMapper sites,
            WorkspaceStore workspace,
            SiteVersionService versions,
            DeployService deploy,
            SessionService sessions,
            CatalogService catalog,
            UserService users,
            CategoryService categories,
            TransactionTemplate transactionTemplate
    ) {
        this.sites = sites;
        this.workspace = workspace;
        this.versions = versions;
        this.deploy = deploy;
        this.sessions = sessions;
        this.catalog = catalog;
        this.users = users;
        this.categories = categories;
        this.transactionTemplate = transactionTemplate;
    }

    // ------------------------------------------------------------ 创建

    /**
     * 创建站点：先在一个事务里占住配额，再做建工作区 / Git / 建会话这些耗时动作。
     *
     * <p><b>建站不生成任何页面</b>：{@code public/} 建出来是空的，{@code tagline} 也留空。
     * 第一版必须由真实模型在用户发出第一句话之后产出 —— 系统不替用户编文案，
     * 也不拿模板糊一版让用户以为那是 AI 做的。
     */
    public SiteDtos.CreatedSite create(User owner, SiteDtos.CreateSiteRequest request) {
        // 组合先校验，避免落一条"建不完整"的站点
        catalog.validate(request.agentId(), request.modelId(), owner.getId());

        // 分类归一化不参与配额判断，放事务外面（它自己要读写 categories）
        String category = categories.normalize(request.category());

        Site site = Objects.requireNonNull(transactionTemplate.execute(status -> {
            long used = countByOwner(owner.getId());
            if (used >= owner.getSiteLimit()) {
                throw new BizException(ErrorCode.SITE_QUOTA_EXCEEDED,
                        "站点位置已用完（上限 " + owner.getSiteLimit() + " 个），删除一个后可继续创建");
            }

            Site created = new Site();
            created.setId(IdGen.of("site"));
            created.setOwnerId(owner.getId());
            created.setName(request.name().trim());
            created.setSlug(SlugUtil.allocate(request.name(), this::slugTaken));
            // tagline 不由系统编：列本来就是 nullable，等用户填或模型生成
            created.setTagline(null);
            created.setDescription(request.idea().trim());
            created.setCategory(category);
            created.setStatus(SiteStatus.DRAFT);
            created.setAutoPublish("PUBLIC".equalsIgnoreCase(request.visibility()));
            sites.insert(created);
            return created;
        }));

        try {
            // 工作区 + 空的 public/ + Git 仓库：有地方可写，但一个文件都不预置
            ensureEmptyWorkspace(site.getId());

            ChatSession session = sessions.create(
                    site.getId(), owner.getId(), site.getName() + " · 第一版",
                    request.agentId(), request.modelId(), "");

            site.setMainSessionId(session.getId());
            site.setUpdatedAt(Timestamps.now());
            sites.updateById(site);

            log.info("[site] 用户 {} 创建站点 {}（slug={}, 引擎={}, 模型={}）",
                    owner.getId(), site.getId(), site.getSlug(), request.agentId(), request.modelId());
            return new SiteDtos.CreatedSite(view(site), session.getId());

        } catch (RuntimeException e) {
            // 创建失败就把占位还回去，避免用户被一条空站点占住名额
            sites.deleteById(site.getId());
            log.error("[site] 创建站点失败，已回滚 {}", site.getId(), e);
            throw e;
        }
    }

    /**
     * 建出 {@code workspaces/{siteId}/} 与空的 {@code public/}，并初始化 Git 仓库。
     *
     * <p>刻意<b>不</b>做首次提交：空目录提交出来的是一个 0 文件的"版本"，
     * 时间线里会多出一条用户没做过的检查点。
     */
    private void ensureEmptyWorkspace(String siteId) {
        versions.ensureRepository(siteId);
        ensureDirectory(workspace.publicDir(siteId));
    }

    private static void ensureDirectory(Path dir) {
        try {
            Files.createDirectories(dir);
        } catch (IOException e) {
            throw new UncheckedIOException("无法创建站点目录: " + dir, e);
        }
    }

    // ------------------------------------------------------------ 查询

    public List<SiteDtos.SiteView> listOwned(String ownerId) {
        return findByOwner(ownerId).stream().map(this::view).toList();
    }

    public SiteDtos.SiteView view(String ownerId, String siteId) {
        return view(owned(ownerId, siteId));
    }

    public Optional<Site> findById(String siteId) {
        if (siteId == null || siteId.isBlank()) {
            return Optional.empty();
        }
        return Optional.ofNullable(sites.selectById(siteId))
                .filter(site -> site.getDeletedAt() == null);
    }

    public Site requireById(String siteId) {
        return findById(siteId).orElseThrow(() -> new BizException(ErrorCode.SITE_NOT_FOUND));
    }

    /** 对象级鉴权：不是自己的站点一律 404，不泄漏存在性 */
    public Site owned(String ownerId, String siteId) {
        if (siteId == null || siteId.isBlank()) {
            throw new BizException(ErrorCode.SITE_NOT_FOUND);
        }
        Site site = sites.selectById(siteId);
        if (site == null || site.getDeletedAt() != null
                || !Objects.equals(site.getOwnerId(), ownerId)) {
            throw new BizException(ErrorCode.SITE_NOT_FOUND);
        }
        return site;
    }

    /** 某用户的全部站点（未删除），最近更新的在前 */
    public List<Site> findByOwner(String ownerId) {
        if (ownerId == null || ownerId.isBlank()) {
            return List.of();
        }
        return sites.selectList(new LambdaQueryWrapper<Site>()
                .eq(Site::getOwnerId, ownerId)
                .isNull(Site::getDeletedAt)
                .orderByDesc(Site::getUpdatedAt)
                .orderByDesc(Site::getId));
    }

    /** 按 slug 找未删除的站点 */
    public Optional<Site> findBySlug(String slug) {
        if (slug == null || slug.isBlank()) {
            return Optional.empty();
        }
        return Optional.ofNullable(sites.selectOne(new LambdaQueryWrapper<Site>()
                .eq(Site::getSlug, slug)
                .isNull(Site::getDeletedAt)
                .last("LIMIT 1")));
    }

    /** slug 是否已被占用（含已软删除的，避免复用已分享出去的链接） */
    public boolean slugTaken(String slug) {
        if (slug == null || slug.isBlank()) {
            return false;
        }
        Long count = sites.selectCount(
                new LambdaQueryWrapper<Site>().eq(Site::getSlug, slug));
        return count != null && count > 0;
    }

    /**
     * 网站中心列表：已公开且未删除，<b>分页</b>返回，可选按分类过滤、按时间或热度排序。
     *
     * <p>过滤（{@code status/deleted_at/category}）、排序、分页全部落在 SQL 里：
     * {@code mapper.selectPage(...)} + 分页插件，因此 {@code total} 是数据库数出来的
     * <b>过滤后总行数</b>，不是"先全量查出来再 {@code subList}"。
     *
     * @param query    已归一化的页码 / 页大小（page 0 基）
     * @param category 分类 label，精确匹配 {@code sites.category}；null / 空白表示不筛
     * @param sort     {@link #SORT_VISITS}（或 {@code hot}）= 最多访问；
     *                 其它任何值（含 null）都是默认的"最新公开"
     */
    public PageResult<Site> findPublicSites(PageQuery query, String category, String sort) {
        QueryWrapper<Site> wrapper = new QueryWrapper<Site>()
                .eq("status", SiteStatus.PUBLISHED.name())
                .isNull("deleted_at");
        if (category != null && !category.isBlank()) {
            wrapper.eq("category", category.trim());
        }
        if (isHotSort(sort)) {
            wrapper.orderByDesc("visits");
        }
        // 兜底排序恒为"最新公开在前"：即使按热度排，同热度的站点顺序也是稳定的
        wrapper.orderByDesc(ORDER_BY_LATEST).orderByDesc("id");
        Page<Site> page = sites.selectPage(query.mybatisPage(), wrapper);
        return query.result(page);
    }

    /** 排序参数是不是"最多访问"（{@code visits} / {@code hot}）；其余一律按最新 */
    private static boolean isHotSort(String sort) {
        if (sort == null) {
            return false;
        }
        String value = sort.trim();
        return SORT_VISITS.equalsIgnoreCase(value) || "hot".equalsIgnoreCase(value);
    }

    /**
     * 网站中心用到的分类：<b>实际有已公开站点的</b>那些分类 label，按字典序。
     *
     * <pre>
     * SELECT DISTINCT category FROM sites
     *  WHERE status = 'PUBLISHED' AND deleted_at IS NULL
     *    AND category IS NOT NULL AND category &lt;&gt; ''
     *  ORDER BY category
     * </pre>
     *
     * <p>刻意<b>不</b>读 {@code categories} 表：那张表是"可选分类清单"（含用户私有分类、
     * 也含一个站点都没有的分类），前端筛选条要的是"点了就一定有结果"的那份，
     * 两者语义不同。用 {@code DISTINCT} 而不是先全查再在内存里去重：分类去重是数据库的本职。
     */
    public List<String> publicCategories() {
        return sites.selectList(new QueryWrapper<Site>()
                        .select("DISTINCT category")
                        .eq("status", SiteStatus.PUBLISHED.name())
                        .isNull("deleted_at")
                        .isNotNull("category")
                        .ne("category", "")
                        .orderByAsc("category"))
                .stream()
                .map(Site::getCategory)
                .filter(Objects::nonNull)
                .toList();
    }

    public long countPublic() {
        Long count = sites.selectCount(new LambdaQueryWrapper<Site>()
                .eq(Site::getStatus, SiteStatus.PUBLISHED)
                .isNull(Site::getDeletedAt));
        return count == null ? 0L : count;
    }

    /** 未删除的站点总数 */
    public long countAll() {
        Long count = sites.selectCount(
                new LambdaQueryWrapper<Site>().isNull(Site::getDeletedAt));
        return count == null ? 0L : count;
    }

    /** 某时刻之后有更新的未删除站点数（"最近有多少站点在动"） */
    public long countActiveSince(Instant since) {
        Long count = sites.selectCount(new LambdaQueryWrapper<Site>()
                .isNull(Site::getDeletedAt)
                .isNotNull(Site::getUpdatedAt)
                .gt(Site::getUpdatedAt, since));
        return count == null ? 0L : count;
    }

    /**
     * 某个时刻之后有站点活动的用户 id（去重）。
     *
     * <p>与 {@link #countActiveSince} 的区别：那个数的是<b>站点</b>，这个数的是<b>人</b>。
     * 算"今天有多少活跃用户"必须在这两个来源（站点更新 + 会话活动）取并集，
     * 否则只聊天没改站点的人会漏掉。
     */
    public List<String> findActiveOwnerIds(Instant since) {
        if (since == null) {
            return List.of();
        }
        return sites.selectObjs(new com.baomidou.mybatisplus.core.conditions.query.QueryWrapper<Site>()
                        .select("DISTINCT owner_id")
                        .isNull("deleted_at")
                        .ge("updated_at", since))
                .stream()
                .filter(java.util.Objects::nonNull)
                .map(Object::toString)
                .toList();
    }

    // ------------------------------------------------------------ 编辑 / 删除

    public SiteDtos.SiteView update(String ownerId, String siteId, SiteDtos.UpdateSiteRequest request) {
        Site site = owned(ownerId, siteId);
        if (request.name() != null && !request.name().isBlank()) {
            site.setName(request.name().trim());
        }
        if (request.tagline() != null) {
            site.setTagline(request.tagline().trim());
        }
        if (request.description() != null) {
            site.setDescription(request.description().trim());
        }
        if (request.category() != null && !request.category().isBlank()) {
            site.setCategory(categories.normalize(request.category()));
        }
        site.setUpdatedAt(Timestamps.now());
        sites.updateById(site);
        return view(site);
    }

    /**
     * 软删除：保留产物与 Git 历史，但立刻不可访问、并释放配额。
     */
    public void delete(String ownerId, String siteId) {
        Site site = owned(ownerId, siteId);
        if (site.getStatus() == SiteStatus.PUBLISHED) {
            deploy.undeploy(site.getId(), site.getSlug());
        }
        site.setStatus(SiteStatus.DELETED);
        site.setDeletedAt(Timestamps.now());
        site.setUpdatedAt(Timestamps.now());
        sites.updateById(site);
        log.info("[site] 站点 {} 已删除（软删除，配额已释放）", siteId);
    }

    // ------------------------------------------------------------ 发布 / 取消

    public SiteDtos.SiteView publish(String ownerId, String siteId) {
        return view(doPublish(owned(ownerId, siteId)));
    }

    /**
     * 真正的发布动作。供 {@link SiteRunHookImpl} 在 autoPublish 时复用。
     *
     * <p><b>错误信息必须指向真正的原因</b>：`SITE_NOT_READY` 说的是"还没生成过产物"，
     * 被管理员下线的站点显然不是这个情况。所以 BLOCKED 单独走 {@link ErrorCode#SITE_BLOCKED}，
     * 并把 {@code offline_reason} 带进消息 —— 作者看到的第一句话就是真正的原因，
     * 以及"下一步能做什么"。
     */
    Site doPublish(Site site) {
        if (site.getStatus() == SiteStatus.BLOCKED) {
            throw new BizException(ErrorCode.SITE_BLOCKED, blockedMessage(site.getOfflineReason()));
        }
        if (!site.getStatus().canPublish()) {
            throw new BizException(ErrorCode.SITE_NOT_READY,
                    "网站还没准备好，先和 Agent 对话生成一版再发布");
        }
        int nextVersion = site.getDeployVersion() + 1;
        Deployment deployment = deploy.deploy(site.getId(), site.getSlug(), nextVersion);

        site.setStatus(SiteStatus.PUBLISHED);
        site.setDeployVersion(nextVersion);
        site.setPublishedAt(Timestamps.now());
        site.setUpdatedAt(Timestamps.now());
        sites.updateById(site);
        log.info("[site] 站点 {} 已发布 v{} -> {}", site.getId(), nextVersion, deployment.getUrl());
        return site;
    }

    /** 下线原因：没填就是"未填写"，不编造理由 */
    static String blockedMessage(String offlineReason) {
        String reason = offlineReason == null || offlineReason.isBlank()
                ? "未填写" : offlineReason.trim();
        return "该站点已被管理员下线，原因：" + reason + "。你可以提交重新上线申请。";
    }

    public SiteDtos.SiteView unpublish(String ownerId, String siteId) {
        Site site = owned(ownerId, siteId);
        if (site.getStatus() == SiteStatus.PUBLISHED) {
            deploy.undeploy(site.getId(), site.getSlug());
            site.setStatus(SiteStatus.READY);
            site.setUpdatedAt(Timestamps.now());
            sites.updateById(site);
            log.info("[site] 站点 {} 已取消公开，URL 立即失效", siteId);
        }
        return view(site);
    }

    /**
     * 管理员强制下线：撤除产物并置 BLOCKED，优先级高于作者设置。
     *
     * <p>原因和时间<b>落到站点上</b>（不只是审计表）：作者在站点详情里要能直接看到
     * "为什么被下线"。同时清空上一轮的申请 —— 新的下线决定覆盖旧的申请。
     *
     * <p>用一条 {@code UPDATE} 完成，不读实体再整行写回：整行写回会把并发下的
     * {@code visits} 自增覆盖掉。
     */
    public void forceOffline(String siteId, String reason) {
        Site site = requireById(siteId);
        deploy.undeploy(site.getId(), site.getSlug());

        Instant now = Timestamps.now();
        String trimmed = trimToNull(reason);
        LambdaUpdateWrapper<Site> update = new LambdaUpdateWrapper<Site>()
                .eq(Site::getId, siteId)
                .set(Site::getStatus, SiteStatus.BLOCKED)
                .set(Site::getOfflineAt, now)
                .set(Site::getUpdatedAt, now)
                .setSql("republish_requested_at = NULL, republish_note = NULL");
        if (trimmed == null) {
            update.setSql("offline_reason = NULL");
        } else {
            update.set(Site::getOfflineReason, trimmed);
        }
        sites.update(null, update);
        log.info("[site] 站点 {} 已被管理员强制下线，原因：{}", siteId, trimmed);
    }

    // ------------------------------------------------------------ 重新上线申请

    /**
     * 作者申请重新上线。
     *
     * <p>只有"被下线"且"还没申请过"的时候允许。申请本身不改状态 ——
     * 站点仍然是 BLOCKED、仍然不可访问，等管理员审批。
     *
     * <p>这里的鉴权<b>不</b>复用 {@link #owned}（它把别人的站点也报 404）：
     * 申请是一个"我对这个站点有话说"的动作，非本人应该拿到明确的 403。
     */
    public SiteDtos.SiteView requestRepublish(String ownerId, String siteId, String note) {
        Site site = requireById(siteId);
        if (!Objects.equals(site.getOwnerId(), ownerId)) {
            throw new BizException(ErrorCode.FORBIDDEN, "只能为自己的站点提交重新上线申请");
        }
        if (site.getRepublishRequestedAt() != null) {
            throw new BizException(ErrorCode.SITE_REPUBLISH_PENDING);
        }
        if (!site.getStatus().canRequestRepublish()) {
            throw new BizException(ErrorCode.SITE_REPUBLISH_NOT_BLOCKED);
        }

        Instant now = Timestamps.now();
        String trimmed = trimToNull(note);
        LambdaUpdateWrapper<Site> update = new LambdaUpdateWrapper<Site>()
                .eq(Site::getId, siteId)
                .set(Site::getRepublishRequestedAt, now)
                .set(Site::getUpdatedAt, now);
        if (trimmed == null) {
            update.setSql("republish_note = NULL");
        } else {
            update.set(Site::getRepublishNote, trimmed);
        }
        sites.update(null, update);
        log.info("[site] 站点 {} 的作者提交了重新上线申请（说明：{}）", siteId, trimmed);
        return view(requireById(siteId));
    }

    /**
     * 作者撤回重新上线申请。
     *
     * <p>把站点从管理员的审核队列里拿回来（{@code republish_requested_at} 就是队列状态本身），
     * 但<b>不改变站点状态</b>：仍然是 BLOCKED、仍然不可访问 —— 撤回不是解封，
     * 只是"我这次先不申请了"。想再申请就重新 POST 一次。
     *
     * <p>鉴权与 {@link #requestRepublish} 对齐：非本人拿到明确的 403，不是 404
     * （"撤回申请"和"提交申请"是同一类动作，错误口径必须一致）。
     *
     * <p><b>清空列必须走 {@code setSql}</b>：MyBatis-Plus 默认
     * {@code update-strategy: NOT_NULL}，把实体的 {@code republishRequestedAt}
     * 置 null 再 {@code updateById} 根本不会生成 {@code SET republish_requested_at = NULL}，
     * 于是"撤回成功了，队列里还挂着" —— 这个坑本模块刚踩过（见 {@link #clearOfflineFields}）。
     */
    public SiteDtos.SiteView withdrawRepublishRequest(String ownerId, String siteId) {
        Site site = requireById(siteId);
        if (!Objects.equals(site.getOwnerId(), ownerId)) {
            throw new BizException(ErrorCode.FORBIDDEN, "只能撤回自己站点的重新上线申请");
        }
        // 两个前提（BLOCKED + 有申请）合成一个错误码：对作者来说这是同一件事
        // ——"我现在没有待处理的申请可撤"。拆成两个码只会让他猜自己踩了哪条。
        if (site.getRepublishRequestedAt() == null || !site.getStatus().canRequestRepublish()) {
            throw new BizException(ErrorCode.SITE_NO_REPUBLISH_REQUEST);
        }

        sites.update(null, new LambdaUpdateWrapper<Site>()
                .eq(Site::getId, siteId)
                .set(Site::getUpdatedAt, Timestamps.now())
                .setSql("republish_requested_at = NULL, republish_note = NULL"));
        log.info("[site] 站点 {} 的作者撤回了重新上线申请（说明：{}），站点仍为 BLOCKED",
                siteId, site.getRepublishNote());
        return view(requireById(siteId));
    }

    /**
     * 管理员视角：待审核的重新上线申请，先申请的先处理（{@code republish_requested_at} 升序）。
     *
     * <p>队列可能很长（每次管理员下线都可能排进一行），所以是<b>分页</b>的：
     * 页码 / 页大小由 {@link PageQuery} 统一归一化，{@code total} 由分页插件数出来。
     */
    public PageResult<Site> findPendingRepublish(PageQuery query) {
        Page<Site> page = sites.selectPage(query.mybatisPage(), new LambdaQueryWrapper<Site>()
                .isNotNull(Site::getRepublishRequestedAt)
                .eq(Site::getStatus, SiteStatus.BLOCKED)
                .isNull(Site::getDeletedAt)
                .orderByAsc(Site::getRepublishRequestedAt)
                .orderByAsc(Site::getId));
        return query.result(page);
    }

    /**
     * 管理员同意重新上线：重新发布一次，成功后清空下线 / 申请字段。
     *
     * <p><b>失败必须保持 BLOCKED</b>：产物缺失时 {@code deploy} 会抛异常，
     * 此时库里一个字段都没动（状态是在内存里改成 READY 的，只有发布成功才落库）。
     * 站点继续挂着下线原因，作者可以修好产物再申请一次。
     */
    public Site approveRepublish(String siteId) {
        Site site = requireById(siteId);
        if (site.getStatus() != SiteStatus.BLOCKED) {
            throw new BizException(ErrorCode.SITE_REPUBLISH_NOT_BLOCKED);
        }
        // 只在内存里放行状态机：BLOCKED 不能直接发布，但管理员审批后可以
        site.setStatus(SiteStatus.READY);
        Site published = doPublish(site);
        clearOfflineFields(siteId);
        log.info("[site] 站点 {} 的重新上线申请已通过，回到 PUBLISHED", siteId);
        return requireById(published.getId());
    }

    /**
     * 管理员驳回重新上线申请：清空申请，用新的 reason 覆盖 {@code offline_reason}。
     *
     * <p>站点仍是 BLOCKED —— 驳回不是解封，只是"再告诉你一次为什么不行"。
     */
    public Site rejectRepublish(String siteId, String reason) {
        Site site = requireById(siteId);
        if (site.getStatus() != SiteStatus.BLOCKED) {
            throw new BizException(ErrorCode.SITE_REPUBLISH_NOT_BLOCKED);
        }
        String trimmed = trimToNull(reason);
        if (trimmed == null) {
            throw new BizException(ErrorCode.PARAM_INVALID, "请填写驳回理由");
        }

        sites.update(null, new LambdaUpdateWrapper<Site>()
                .eq(Site::getId, siteId)
                .set(Site::getOfflineReason, trimmed)
                .set(Site::getUpdatedAt, Timestamps.now())
                .setSql("republish_requested_at = NULL, republish_note = NULL"));
        log.info("[site] 站点 {} 的重新上线申请被驳回，理由：{}", siteId, trimmed);
        return requireById(siteId);
    }

    /**
     * 清空下线 / 申请相关的四个字段。
     *
     * <p>必须用 {@code setSql} 显式写 {@code NULL}：MyBatis-Plus 的
     * {@code updateById} 默认跳过 null 字段（{@code update-strategy: NOT_NULL}），
     * 把实体字段置 null 根本不会生成 {@code SET xxx = NULL}。
     */
    private void clearOfflineFields(String siteId) {
        sites.update(null, new LambdaUpdateWrapper<Site>()
                .eq(Site::getId, siteId)
                .setSql("offline_reason = NULL, offline_at = NULL, "
                        + "republish_requested_at = NULL, republish_note = NULL"));
    }

    private static String trimToNull(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    // ------------------------------------------------------------ 版本

    public List<SiteDtos.VersionView> versions(String ownerId, String siteId) {
        owned(ownerId, siteId);
        return versions.log(siteId);
    }

    public List<SiteDtos.VersionView> rollback(String ownerId, String siteId, String sha) {
        Site site = owned(ownerId, siteId);
        versions.rollback(siteId, sha);
        site.setUpdatedAt(Timestamps.now());
        sites.updateById(site);
        return versions.log(siteId);
    }

    // ------------------------------------------------------------ 网站中心

    /**
     * 网站中心：<b>一页</b>公开站点 + 全站统计。
     *
     * <p>列表口径见 {@link #findPublicSites}；统计口径见 {@link #countPublic} /
     * {@link #countActiveSince} —— 两个数字都是<b>全站</b>的，
     * 不因为筛了某个分类、翻到了第 N 页而变小。
     */
    public SiteDtos.CenterResponse center(PageQuery query, String category, String sort) {
        PageResult<Site> sitesPage = findPublicSites(query, category, sort);
        List<SiteDtos.PublicSiteView> items = sitesPage.items().stream()
                .map(site -> SiteDtos.PublicSiteView.of(site, ownerNameOf(site.getOwnerId())))
                .toList();
        return SiteDtos.CenterResponse.of(
                query.result(items, sitesPage.total()),
                new SiteDtos.CenterStats(countPublic(),
                        countActiveSince(Instant.now().minusSeconds(ACTIVE_WINDOW_SECONDS))));
    }

    /**
     * 按 slug 给公开站点的访问量 +1。
     *
     * <p>只有"已公开 + 未删除"的站点会被计数：一条 {@code UPDATE} 同时完成
     * 过滤与自增，既不查实体，也不会在并发下丢计数。
     * 计数为 0 行（slug 不存在、已下线、已删除）不算错误，静默返回。
     *
     * <p>调用方是 {@code POST /api/public/visit}，它由 Nginx 的 {@code mirror}
     * 子请求触发，所以这里<b>不</b>做任何鉴权，也不修改 {@code updated_at} ——
     * 被访问不是"站点被改动"。
     */
    public void registerVisitBySlug(String slug) {
        registerVisitBySlug(slug, null);
    }

    /**
     * 按 slug 给公开站点的访问量 +1，<b>但不数站点主人自己</b>。
     *
     * <p>作者刷新自己的站点不是"有人来看"，把它算进访问量只会让数据骗人。
     * 排除过滤落在同一条 {@code UPDATE} 的 {@code WHERE} 里
     * （{@code owner_id <> 访客}），仍然是原子自增、不查实体：
     * 先查实体再判断会多一次往返，还会在并发下把计数写丢。
     *
     * <p>管理员访问别人的站点<b>照常计数</b>：只有"主人"被排除。
     *
     * @param visitorId 当前登录用户 id；未登录传 {@code null}（匿名访问一律计数）
     */
    public void registerVisitBySlug(String slug, String visitorId) {
        if (slug == null || slug.isBlank()) {
            return;
        }
        LambdaUpdateWrapper<Site> update = new LambdaUpdateWrapper<Site>()
                .eq(Site::getSlug, slug)
                .eq(Site::getStatus, SiteStatus.PUBLISHED)
                .isNull(Site::getDeletedAt)
                .setSql("visits = visits + 1");
        if (visitorId != null && !visitorId.isBlank()) {
            update.ne(Site::getOwnerId, visitorId);
        }
        int updated = sites.update(null, update);
        if (updated == 0) {
            log.debug("[site] 忽略访问计数：slug={} 不是已公开站点，或访问者就是站点主人", slug);
        }
    }

    public long countByOwner(String ownerId) {
        if (ownerId == null || ownerId.isBlank()) {
            return 0L;
        }
        Long count = sites.selectCount(new LambdaQueryWrapper<Site>()
                .eq(Site::getOwnerId, ownerId)
                .isNull(Site::getDeletedAt));
        return count == null ? 0L : count;
    }

    // ------------------------------------------------------------ 视图组装

    public SiteDtos.SiteView view(Site site) {
        String agentId = null;
        String modelId = null;
        if (site.getMainSessionId() != null) {
            Optional<ChatSession> session = sessions.findOwned(site.getOwnerId(), site.getMainSessionId());
            if (session.isPresent()) {
                agentId = session.get().getAgentId();
                modelId = session.get().getModelId();
            }
        }
        return SiteDtos.SiteView.of(site, agentId, modelId);
    }

    private String ownerNameOf(String ownerId) {
        return users.byId(ownerId).map(User::getNickname).orElse("");
    }
}
