package com.gmweb.repo;

import com.gmweb.model.PageAsset;
import jakarta.persistence.LockModeType;
import java.util.Collection;
import java.util.Optional;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Slice;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface PageAssetRepository extends JpaRepository<PageAsset, Long> {
  Optional<PageAsset> findByTenantIdAndId(long tenantId, long id);

  @Query("""
      select asset from PageAsset asset where asset.tenantId = :tenant
      and (asset.ownerId = :user or asset.teamId in :teams)
      and (:search = '' or lower(asset.name) like lower(concat('%', :search, '%')))
      order by asset.updatedAt desc, asset.id desc
      """)
  Slice<PageAsset> catalog(@Param("tenant") long tenantId, @Param("user") long userId,
      @Param("teams") Collection<Long> teams, @Param("search") String search, Pageable page);

  @Lock(LockModeType.PESSIMISTIC_WRITE)
  @Query("select asset from PageAsset asset where asset.tenantId = :tenant and asset.id = :id")
  Optional<PageAsset> lock(@Param("tenant") long tenantId, @Param("id") long id);
}
