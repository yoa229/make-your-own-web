package com.loom.service;

import com.loom.domain.ChatSession;
import com.loom.domain.Site;
import com.loom.domain.UserAccount;
import com.loom.dto.Dtos;
import com.loom.repo.ChatSessionRepository;
import com.loom.repo.SiteRepository;
import com.loom.web.ApiErrorException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

@Service
public class SiteService {
    private final SiteRepository sites;
    private final ChatSessionRepository sessions;
    private final CatalogService catalog;
    private final SiteGenerator generator;
    private final WorkspaceService workspace;
    private final GitService git;
    private final ViewService views;

    public SiteService(
            SiteRepository sites, ChatSessionRepository sessions, CatalogService catalog,
            SiteGenerator generator, WorkspaceService workspace, GitService git, ViewService views
    ) {
        this.sites = sites;
        this.sessions = sessions;
        this.catalog = catalog;
        this.generator = generator;
        this.workspace = workspace;
        this.git = git;
        this.views = views;
    }

    @Transactional(readOnly = true)
    public List<Dtos.SiteView> mine(UserAccount user) {
        return sites.findByOwnerIdAndDeletedAtIsNullOrderByUpdatedAtDesc(user.getId())
                .stream().map(views::site).toList();
    }

    @Transactional(readOnly = true)
    public List<Dtos.SiteView> publicSites() {
        return sites.findByVisibilityAndStatusAndDeletedAtIsNullOrderByPublishedAtDesc(
                        Site.Visibility.PUBLIC, Site.SiteStatus.RUNNING)
                .stream().map(views::site).toList();
    }

    @Transactional
    public Created create(UserAccount owner, Dtos.CreateSiteRequest request) {
        long used = sites.countByOwnerIdAndDeletedAtIsNull(owner.getId());
        if (used >= owner.getSiteLimit()) {
            throw new ApiErrorException(HttpStatus.CONFLICT, "SITE_LIMIT_REACHED",
                    "每个账号最多拥有 2 个站点。删除一个站点后可继续创建。");
        }
        catalog.validate(request.agentId(), request.modelId());
        Site site = new Site();
        site.setId("site_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12));
        site.setOwner(owner);
        site.setName(request.name().trim());
        site.setSlug(allocateSlug(request.name()));
        site.setCategory(request.category());
        site.setTagline(defaultTagline(request.category()));
        site.setDescription(request.idea());
        site.setAgentId(request.agentId());
        site.setModelId(request.modelId());
        site.setTemplate(generator.templateFor(request.category(), request.name()));
        site.setStatus(Site.SiteStatus.DRAFT);
        site.setVisibility("PUBLIC".equalsIgnoreCase(request.visibility())
                ? Site.Visibility.PUBLIC : Site.Visibility.PRIVATE);
        site.setCreatedAt(Instant.now());
        site.setUpdatedAt(Instant.now());
        sites.save(site);

        workspace.prepareSite(site.getId());
        generator.generate(site.getId(), generator.contentFor(site, request.idea()), workspace);
        workspace.copyPublicToPreview(site.getId());
        try {
            git.ensureRepository(site.getId());
            git.commitAll(site.getId(), "Create site · " + site.getName());
        } catch (Exception ignored) {}

        ChatSession session = new ChatSession();
        session.setId("ses_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12));
        session.setOwner(owner);
        session.setSite(site);
        session.setTitle(site.getName() + " · 第一版");
        session.setAgentId(request.agentId());
        session.setModelId(request.modelId());
        session.setSystemPrompt(CatalogService.DEFAULT_SYSTEM_PROMPT);
        session.setStatus(ChatSession.SessionStatus.IDLE);
        session.setCreatedAt(Instant.now());
        session.setUpdatedAt(Instant.now());
        sessions.save(session);
        site.setMainSessionId(session.getId());
        sites.save(site);

        return new Created(views.site(site), session.getId());
    }

    @Transactional(readOnly = true)
    public Dtos.SiteView view(UserAccount owner, String siteId) {
        return views.site(owned(owner, siteId));
    }

    @Transactional(readOnly = true)
    public Site owned(UserAccount owner, String siteId) {
        Site site = sites.findByIdAndDeletedAtIsNull(siteId)
                .orElseThrow(() -> new ApiErrorException(HttpStatus.NOT_FOUND, "SITE_NOT_FOUND", "站点不存在"));
        if (!site.getOwner().getId().equals(owner.getId())) {
            throw new ApiErrorException(HttpStatus.NOT_FOUND, "SITE_NOT_FOUND", "站点不存在");
        }
        return site;
    }

    @Transactional
    public Dtos.SiteView update(UserAccount owner, String siteId, Dtos.UpdateSiteRequest request) {
        Site site = owned(owner, siteId);
        if (request.name() != null && !request.name().isBlank()) site.setName(request.name().trim());
        if (request.tagline() != null) site.setTagline(request.tagline().trim());
        if (request.description() != null) site.setDescription(request.description().trim());
        if (request.category() != null && !request.category().isBlank()) site.setCategory(request.category());
        if (request.visibility() != null) {
            if ("PUBLIC".equalsIgnoreCase(request.visibility())) {
                site.setVisibility(Site.Visibility.PUBLIC);
                site.setStatus(Site.SiteStatus.RUNNING);
                site.setPublishedAt(Instant.now());
            } else {
                site.setVisibility(Site.Visibility.PRIVATE);
                if (site.getStatus() == Site.SiteStatus.RUNNING) site.setStatus(Site.SiteStatus.READY);
            }
        }
        site.setUpdatedAt(Instant.now());
        sites.save(site);
        return views.site(site);
    }

    @Transactional
    public Dtos.SiteView publish(UserAccount owner, String siteId) {
        Site site = owned(owner, siteId);
        if (site.getStatus() == Site.SiteStatus.DRAFT || site.getStatus() == Site.SiteStatus.BUILDING) {
            throw new ApiErrorException(HttpStatus.CONFLICT, "SITE_NOT_READY", "网站还在织，完成后才能公开");
        }
        site.setVisibility(Site.Visibility.PUBLIC);
        site.setStatus(Site.SiteStatus.RUNNING);
        site.setPublishedAt(Instant.now());
        site.setUpdatedAt(Instant.now());
        sites.save(site);
        return views.site(site);
    }

    @Transactional
    public Dtos.SiteView unpublish(UserAccount owner, String siteId) {
        Site site = owned(owner, siteId);
        site.setVisibility(Site.Visibility.PRIVATE);
        if (site.getStatus() == Site.SiteStatus.RUNNING) site.setStatus(Site.SiteStatus.READY);
        site.setUpdatedAt(Instant.now());
        sites.save(site);
        return views.site(site);
    }

    @Transactional
    public void delete(UserAccount owner, String siteId) {
        Site site = owned(owner, siteId);
        site.setDeletedAt(Instant.now());
        site.setStatus(Site.SiteStatus.DELETED);
        site.setVisibility(Site.Visibility.PRIVATE);
        site.setUpdatedAt(Instant.now());
        sites.save(site);
    }

    @Transactional(readOnly = true)
    public Site publicBySlug(String slug) {
        return sites.findBySlugAndDeletedAtIsNull(slug)
                .filter(s -> s.getVisibility() == Site.Visibility.PUBLIC)
                .filter(s -> s.getStatus() == Site.SiteStatus.RUNNING)
                .orElseThrow(() -> new ApiErrorException(HttpStatus.NOT_FOUND, "SITE_NOT_FOUND", "网站不存在或未公开"));
    }

    @Transactional
    public void registerVisit(String siteId) {
        sites.findById(siteId).ifPresent(site -> {
            site.setVisits(site.getVisits() + 1);
            sites.save(site);
        });
    }

    private String allocateSlug(String name) {
        String base = name.toLowerCase(Locale.ROOT)
                .replaceAll("[^a-z0-9]+", "-")
                .replaceAll("^-+|-+$", "");
        if (base.length() < 3) base = "site";
        base = base.substring(0, Math.min(24, base.length()));
        String slug = base;
        int n = 1;
        while (sites.findBySlug(slug).isPresent()) {
            slug = base + "-" + (++n);
        }
        return slug;
    }

    private String defaultTagline(String category) {
        String c = category == null ? "" : category;
        if (c.contains("花") || c.contains("生活")) return "把日常，过成一个小地方。";
        if (c.contains("咖啡") || c.contains("食物")) return "把时间煮慢一点。";
        if (c.contains("音乐") || c.contains("播客")) return "在噪声里，听见自己。";
        if (c.contains("建筑") || c.contains("设计")) return "空间是光的容器。";
        if (c.contains("星") || c.contains("艺术")) return "为迷路的人，保存一点光。";
        if (c.contains("书") || c.contains("阅读")) return "书页之间，有一架纸飞机。";
        return "把想法，做成一个地方。";
    }

    public record Created(Dtos.SiteView site, String sessionId) {}
}
