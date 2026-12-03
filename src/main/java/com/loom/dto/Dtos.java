package com.loom.dto;

import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

import java.time.Instant;
import java.util.List;

public final class Dtos {
    private Dtos() {}

    public record UserView(
            String id, String name, String handle, String initial,
            String email, String role, int siteLimit
    ) {}

    public record AgentView(
            String id, String name, String vendor, String version,
            String description, String accent, String status,
            List<String> models, List<String> strengths
    ) {}

    public record ModelView(
            String id, String name, String provider, String protocol,
            String context, String speed, String note, String badge,
            boolean supportsVision, boolean platformFree
    ) {}

    public record SiteView(
            String id, String name, String slug, String tagline, String description,
            String category, String accent, String surface, String template,
            String agentId, String modelId, String status, String visibility,
            String url, String previewUrl, String ownerName, String ownerHandle,
            String ownerInitial, String mainSessionId,
            Instant createdAt, Instant updatedAt, Instant publishedAt,
            long visits, int buildSeconds, double sizeKb
    ) {}

    public record ToolEventView(
            String id, String kind, String title, String detail,
            String status, int duration
    ) {}

    public record MessageView(
            String id, int seq, String role, String content,
            Instant createdAt, List<ToolEventView> events
    ) {}

    public record SessionView(
            String id, String siteId, String siteName, String title,
            String agentId, String modelId, String systemPrompt,
            String status, int tokens, int contextUsed,
            Instant createdAt, Instant updatedAt, List<MessageView> messages
    ) {}

    public record GitCommitView(
            String sha, String shortSha, String message, String createdAt,
            int files, int insertions, int deletions
    ) {}

    public record QuotaView(
            long freeTokens, long usedTokens, long remaining,
            int sitesUsed, int siteLimit, Instant resetAt
    ) {}

    public record StatsView(
            long publicSites, long buildsToday, long agentsOnline, int avgBuildSeconds
    ) {}

    public record BootstrapView(
            UserView user, List<AgentView> agents, List<ModelView> models,
            List<SiteView> sites, List<SiteView> publicSites,
            List<SessionView> sessions, QuotaView quota, StatsView stats
    ) {}

    public record AuthResponse(UserView user, boolean ok) {}

    public record LoginRequest(
            @Email @NotBlank String email,
            @NotBlank String password
    ) {}

    public record RegisterRequest(
            @Email @NotBlank String email,
            @NotBlank @Size(min = 10, max = 100) String password,
            @NotBlank @Size(max = 40) String name
    ) {}

    public record MagicLinkRequest(@Email @NotBlank String email) {}

    public record MagicLinkResponse(boolean sent, String devLink) {}

    public record CreateSiteRequest(
            @NotBlank @Size(max = 40) String name,
            @NotBlank @Size(max = 500) String idea,
            @NotBlank String category,
            @NotBlank String agentId,
            @NotBlank String modelId,
            @NotBlank String visibility
    ) {}

    public record UpdateSiteRequest(
            @Size(max = 40) String name,
            @Size(max = 120) String tagline,
            @Size(max = 2000) String description,
            String category,
            String visibility
    ) {}

    public record SendMessageRequest(@NotBlank @Size(max = 12000) String content) {}

    public record RollbackRequest(@NotBlank String sha) {}

    public record PublishRequest(boolean listed) {}

    public record UpdateSessionRequest(
            String agentId,
            String modelId,
            @Size(max = 8000) String systemPrompt
    ) {}

    public record AdminOverview(
            long users, long sites, long runs, long publicSites,
            double estimatedCost, List<AdminUserView> userList,
            List<AdminRiskView> risks
    ) {}

    public record AdminUserView(
            String id, String name, String email, String handle, String role,
            boolean suspended, long siteCount, long sessionCount, Instant createdAt
    ) {}

    public record AdminRiskView(
            String id, String user, String site, int score,
            String reason, String status, Instant createdAt
    ) {}
}
