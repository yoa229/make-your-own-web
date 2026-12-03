package com.loom.domain;

import jakarta.persistence.*;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.time.Instant;

@Entity
@Table(name = "chat_messages", indexes = {
        @Index(name = "idx_messages_session_seq", columnList = "session_id, seq", unique = true)
})
@Getter
@Setter
@NoArgsConstructor
public class ChatMessage {
    @Id
    private String id;

    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "session_id", nullable = false)
    private ChatSession session;

    @Column(nullable = false)
    private int seq;

    @Column(nullable = false)
    private String role;

    @Lob
    @Column(nullable = false, columnDefinition = "CLOB")
    private String content;

    @Lob
    @Column(name = "events_json", columnDefinition = "CLOB")
    private String eventsJson;

    @Column(name = "created_at", nullable = false)
    private Instant createdAt = Instant.now();
}
