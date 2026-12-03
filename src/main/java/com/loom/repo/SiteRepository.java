package com.loom.repo;

import com.loom.domain.Site;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
import java.util.Optional;

public interface SiteRepository extends JpaRepository<Site, String> {
    List<Site> findByOwnerIdAndDeletedAtIsNullOrderByUpdatedAtDesc(String ownerId);
    long countByOwnerIdAndDeletedAtIsNull(String ownerId);
    Optional<Site> findByIdAndDeletedAtIsNull(String id);
    Optional<Site> findBySlugAndDeletedAtIsNull(String slug);
    Optional<Site> findBySlug(String slug);
    List<Site> findByVisibilityAndStatusAndDeletedAtIsNullOrderByPublishedAtDesc(Site.Visibility visibility, Site.SiteStatus status);
    List<Site> findAllByDeletedAtIsNullOrderByCreatedAtDesc();
}
