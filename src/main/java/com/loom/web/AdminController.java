package com.loom.web;

import com.loom.domain.Site;
import com.loom.domain.UserAccount;
import com.loom.dto.Dtos;
import com.loom.repo.ChatSessionRepository;
import com.loom.repo.SiteRepository;
import com.loom.repo.UserAccountRepository;
import org.springframework.http.HttpStatus;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;

import java.time.Instant;
import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/api/admin")
public class AdminController {
    private final UserAccountRepository users;
    private final SiteRepository sites;
    private final ChatSessionRepository sessions;

    public AdminController(UserAccountRepository users, SiteRepository sites, ChatSessionRepository sessions) {
        this.users = users;
        this.sites = sites;
        this.sessions = sessions;
    }

    @GetMapping("/overview")
    @Transactional(readOnly = true)
    public Dtos.AdminOverview overview() {
        List<Dtos.AdminUserView> userViews = users.findAll().stream().map(u -> new Dtos.AdminUserView(
                u.getId(), u.getName(), u.getEmail(), u.getHandle(), u.getRole().name(),
                u.isSuspended(),
                sites.countByOwnerIdAndDeletedAtIsNull(u.getId()),
                sessions.countByOwnerId(u.getId()),
                u.getCreatedAt()
        )).toList();
        List<Dtos.AdminRiskView> risks = List.of(
                new Dtos.AdminRiskView("risk_1", "周野", "NOISE 独立电台", 72,
                        "公开站点包含外部追踪脚本，已自动阻断发布", "PENDING", Instant.now().minusSeconds(3600)),
                new Dtos.AdminRiskView("risk_2", "开开", "夜航星座馆", 41,
                        "图片体积异常，建议人工复核", "REVIEWED", Instant.now().minusSeconds(86400))
        );
        long publicCount = sites.findByVisibilityAndStatusAndDeletedAtIsNullOrderByPublishedAtDesc(
                Site.Visibility.PUBLIC, Site.SiteStatus.RUNNING).size();
        long activeSites = sites.findAllByDeletedAtIsNullOrderByCreatedAtDesc().size();
        return new Dtos.AdminOverview(
                users.count(), activeSites, sessions.count(), publicCount,
                12.84, userViews, risks
        );
    }

    @PostMapping("/users/{id}/force-logout")
    @Transactional
    public Map<String, Object> forceLogout(@PathVariable String id) {
        UserAccount user = users.findById(id)
                .orElseThrow(() -> new ApiErrorException(HttpStatus.NOT_FOUND, "USER_NOT_FOUND", "用户不存在"));
        user.setSessionVersion(user.getSessionVersion() + 1);
        users.save(user);
        return Map.of("ok", true, "message", "已强制下线");
    }

    @PostMapping("/users/{id}/suspend")
    @Transactional
    public Map<String, Object> suspend(@PathVariable String id) {
        UserAccount user = users.findById(id)
                .orElseThrow(() -> new ApiErrorException(HttpStatus.NOT_FOUND, "USER_NOT_FOUND", "用户不存在"));
        user.setSuspended(!user.isSuspended());
        user.setSessionVersion(user.getSessionVersion() + 1);
        users.save(user);
        return Map.of("ok", true, "suspended", user.isSuspended());
    }

    @PostMapping("/sites/{id}/offline")
    @Transactional
    public Map<String, Object> offline(@PathVariable String id) {
        Site site = sites.findById(id)
                .orElseThrow(() -> new ApiErrorException(HttpStatus.NOT_FOUND, "SITE_NOT_FOUND", "站点不存在"));
        site.setStatus(Site.SiteStatus.BLOCKED);
        site.setVisibility(Site.Visibility.PRIVATE);
        site.setUpdatedAt(Instant.now());
        sites.save(site);
        return Map.of("ok", true);
    }

    @PostMapping("/risk-flags/{id}/review")
    public Map<String, Object> review(@PathVariable String id) {
        return Map.of("ok", true, "id", id);
    }
}
