package com.loom.domain;

import jakarta.persistence.*;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.time.Instant;

@Entity
@Table(name = "sites")
@Getter
@Setter
@NoArgsConstructor
public class Site {
    @Id
    private String id;

    @ManyToOne(fetch = FetchType.EAGER, optional = false)
    @JoinColumn(name = "owner_id", nullable = false)
    private UserAccount owner;

    @Column(nullable = false)
    private String name;

    @Column(nullable = false, unique = true)
    private String slug;

    @Column(nullable = false)
    private String tagline = "";

    @Column(length = 2000)
    private String description = "";

    @Column(nullable = false)
    private String category = "个人网站";

    @Column(nullable = false)
    private String accent = "#1E4D3A";

    @Column(nullable = false)
    private String surface = "#F2EFE6";

    @Column(nullable = false)
    private String template = "editorial";

    @Column(name = "agent_id", nullable = false)
    private String agentId = "dsh";

    @Column(name = "model_id", nullable = false)
    private String modelId = "deepseek-v3.2";

    @Column(name = "main_session_id")
    private String mainSessionId;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false)
    private SiteStatus status = SiteStatus.DRAFT;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false)
    private Visibility visibility = Visibility.PRIVATE;

    @Column(nullable = false)
    private long visits = 0;

    @Column(name = "build_seconds", nullable = false)
    private int buildSeconds = 0;

    @Column(name = "size_kb", nullable = false)
    private double sizeKb = 0;

    @Column(name = "created_at", nullable = false)
    private Instant createdAt = Instant.now();

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt = Instant.now();

    @Column(name = "published_at")
    private Instant publishedAt;

    @Column(name = "deleted_at")
    private Instant deletedAt;

    public enum SiteStatus { DRAFT, BUILDING, READY, RUNNING, STOPPED, FAILED, BLOCKED, DELETED }

    public enum Visibility { PUBLIC, PRIVATE }
}
