package com.loom.service;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.loom.config.LoomProperties;
import com.loom.domain.ChatMessage;
import com.loom.domain.ChatSession;
import com.loom.domain.Site;
import com.loom.domain.UserAccount;
import com.loom.dto.Dtos;
import com.loom.repo.ChatMessageRepository;
import com.loom.repo.ChatSessionRepository;
import com.loom.repo.SiteRepository;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.time.temporal.TemporalAdjusters;
import java.util.List;

@Service
public class ViewService {
    private static final TypeReference<List<Dtos.ToolEventView>> EVENT_LIST = new TypeReference<>() {};

    private final LoomProperties properties;
    private final SiteRepository sites;
    private final ChatSessionRepository sessions;
    private final ChatMessageRepository messages;
    private final ObjectMapper objectMapper;

    public ViewService(
            LoomProperties properties,
            SiteRepository sites,
            ChatSessionRepository sessions,
            ChatMessageRepository messages,
            ObjectMapper objectMapper
    ) {
        this.properties = properties;
        this.sites = sites;
        this.sessions = sessions;
        this.messages = messages;
        this.objectMapper = objectMapper;
    }

    @Transactional(readOnly = true)
    public Dtos.SiteView site(Site site) {
        UserAccount owner = site.getOwner();
        return new Dtos.SiteView(
                site.getId(), site.getName(), site.getSlug(), site.getTagline(), site.getDescription(),
                site.getCategory(), site.getAccent(), site.getSurface(), site.getTemplate(),
                site.getAgentId(), site.getModelId(), site.getStatus().name(), site.getVisibility().name(),
                publicUrl(site), "/api/sites/" + site.getId() + "/preview/",
                owner.getName(), owner.getHandle(), owner.getInitial(), site.getMainSessionId(),
                site.getCreatedAt(), site.getUpdatedAt(), site.getPublishedAt(),
                site.getVisits(), site.getBuildSeconds(), site.getSizeKb()
        );
    }

    public String publicUrl(Site site) {
        String suffix = properties.publicHostSuffix();
        if (suffix != null && !suffix.isBlank()) {
            return properties.publicScheme() + "://" + site.getSlug() + "." + suffix.replaceFirst("^\\.", "") + "/";
        }
        return "/s/" + site.getSlug() + "/";
    }

    @Transactional(readOnly = true)
    public Dtos.SessionView session(ChatSession session) {
        List<Dtos.MessageView> views = messages.findBySessionIdOrderBySeqAsc(session.getId())
                .stream().map(this::message).toList();
        return new Dtos.SessionView(
                session.getId(), session.getSite().getId(), session.getSite().getName(), session.getTitle(),
                session.getAgentId(), session.getModelId(), session.getSystemPrompt(),
                session.getStatus().name(), session.getTokens(), session.getContextUsed(),
                session.getCreatedAt(), session.getUpdatedAt(), views
        );
    }

    private Dtos.MessageView message(ChatMessage message) {
        List<Dtos.ToolEventView> events = List.of();
        if (message.getEventsJson() != null && !message.getEventsJson().isBlank()) {
            try {
                events = objectMapper.readValue(message.getEventsJson(), EVENT_LIST);
            } catch (Exception ignored) {
                events = List.of();
            }
        }
        return new Dtos.MessageView(
                message.getId(), message.getSeq(), message.getRole(),
                message.getContent(), message.getCreatedAt(), events
        );
    }

    @Transactional(readOnly = true)
    public Dtos.QuotaView quota(UserAccount user) {
        int usedSites = (int) sites.countByOwnerIdAndDeletedAtIsNull(user.getId());
        List<ChatSession> own = sessions.findByOwnerIdOrderByUpdatedAtDesc(user.getId());
        long usedTokens = own.stream().mapToLong(ChatSession::getTokens).sum();
        long free = properties.freeTokens();
        Instant reset = LocalDate.now(ZoneOffset.UTC)
                .with(TemporalAdjusters.firstDayOfNextMonth())
                .atStartOfDay().toInstant(ZoneOffset.UTC);
        return new Dtos.QuotaView(free, usedTokens, Math.max(0, free - usedTokens),
                usedSites, user.getSiteLimit(), reset);
    }

    @Transactional(readOnly = true)
    public Dtos.StatsView stats() {
        List<Site> publicSites = sites.findByVisibilityAndStatusAndDeletedAtIsNullOrderByPublishedAtDesc(
                Site.Visibility.PUBLIC, Site.SiteStatus.RUNNING);
        Instant startOfDay = LocalDate.now(ZoneOffset.UTC).atStartOfDay().toInstant(ZoneOffset.UTC);
        long buildsToday = sites.findAllByDeletedAtIsNullOrderByCreatedAtDesc().stream()
                .filter(s -> s.getUpdatedAt() != null && s.getUpdatedAt().isAfter(startOfDay)).count();
        int avg = (int) Math.round(sites.findAllByDeletedAtIsNullOrderByCreatedAtDesc().stream()
                .filter(s -> s.getBuildSeconds() > 0)
                .mapToInt(Site::getBuildSeconds).average().orElse(192));
        return new Dtos.StatsView(publicSites.size(), buildsToday, 2, avg);
    }
}
