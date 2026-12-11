package com.gmweb.repo;

import com.gmweb.model.ConfigRevision;
import com.gmweb.model.PageDefinition;
import jakarta.persistence.LockModeType;
import java.util.List;
import java.util.Optional;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface PageDefinitionRepository extends JpaRepository<PageDefinition, Long> {
  List<PageDefinition> findByModuleKey(String moduleKey);
  List<PageDefinition> findByTenantId(Long tenantId);
  List<PageDefinition> findByTenantIdAndModuleKey(Long tenantId, String moduleKey);
  Optional<PageDefinition> findByTenantIdAndId(Long tenantId, Long id);
  long countByModuleKey(String moduleKey);

  @Lock(LockModeType.PESSIMISTIC_WRITE)
  @Query("select p from PageDefinition p where p.tenantId = :tenant and p.id = :id")
  Optional<PageDefinition> lock(@Param("tenant") long tenant, @Param("id") long id);

  List<PageDefinition> findByTenantIdAndRouteAndEnabledTrueAndPublishedTrueOrderByIdAsc(Long tenantId, String route);

  @Query("""
      select page as draft, published as published
      from PageDefinition page
      left join ConfigRevision published on published.tenantId = page.tenantId
        and published.resourceKind = 'page-definitions' and published.resourceId = page.id
        and published.revision = page.activeRevision
      where page.tenantId = :tenant and page.id > :after
      order by page.id
      """)
  List<AssetCandidate> assetCandidates(@Param("tenant") long tenantId, @Param("after") long after, Pageable limit);

  interface AssetCandidate {
    PageDefinition getDraft();
    ConfigRevision getPublished();
  }
}
