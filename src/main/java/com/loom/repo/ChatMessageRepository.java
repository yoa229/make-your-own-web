package com.loom.repo;

import com.loom.domain.ChatMessage;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
import java.util.Optional;

public interface ChatMessageRepository extends JpaRepository<ChatMessage, String> {
    List<ChatMessage> findBySessionIdOrderBySeqAsc(String sessionId);
    Optional<ChatMessage> findTopBySessionIdOrderBySeqDesc(String sessionId);
}
