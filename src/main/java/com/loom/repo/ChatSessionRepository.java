package com.loom.repo;

import com.loom.domain.ChatSession;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
import java.util.Optional;

public interface ChatSessionRepository extends JpaRepository<ChatSession, String> {
    List<ChatSession> findByOwnerIdOrderByUpdatedAtDesc(String ownerId);
    Optional<ChatSession> findByIdAndOwnerId(String id, String ownerId);
    Optional<ChatSession> findFirstBySiteIdOrderByUpdatedAtDesc(String siteId);
    List<ChatSession> findBySiteIdOrderByUpdatedAtDesc(String siteId);
    long countByOwnerId(String ownerId);
}
