package com.loom.domain;

import jakarta.persistence.*;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.time.Instant;

@Entity
@Table(name = "chat_sessions")
@Getter
@Setter
@NoArgsConstructor
public class ChatSession {
    @Id
    private String id;

    @ManyToOne(fetch = FetchType.EAGER, optional = false)
    @JoinColumn(name = "owner_id", nullable = false)
    private UserAccount owner;

    @ManyToOne(fetch = FetchType.EAGER, optional = false)
    @JoinColumn(name = "site_id", nullable = false)
    private Site site;

    @Column(nullable = false)
    private String title;

    @Column(name = "agent_id", nullable = false)
    private String agentId = "dsh";

    @Column(name = "model_id", nullable = false)
    private String modelId = "deepseek-v3.2";

    @Lob
    @Column(name = "system_prompt", nullable = false, columnDefinition = "CLOB")
    private String systemPrompt = "";

    @Enumerated(EnumType.STRING)
    @Column(nullable = false)
    private SessionStatus status = SessionStatus.IDLE;

    @Column(nullable = false)
    private int tokens = 0;

    @Column(name = "context_used", nullable = false)
    private int contextUsed = 0;

    @Column(name = "created_at", nullable = false)
    private Instant createdAt = Instant.now();

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt = Instant.now();

    public enum SessionStatus { IDLE, RUNNING, DONE, ERROR }
}
