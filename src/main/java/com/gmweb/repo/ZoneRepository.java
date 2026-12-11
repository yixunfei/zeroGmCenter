package com.gmweb.repo;

import com.gmweb.model.Zone;
import jakarta.persistence.LockModeType;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface ZoneRepository extends JpaRepository<Zone, Long> {
  List<Zone> findByTenantId(Long tenantId);
  List<Zone> findByTenantIdOrderBySortOrderAscIdAsc(Long tenantId);
  List<Zone> findByTenantIdAndGameIdOrderBySortOrderAscIdAsc(Long tenantId, Long gameId);
  List<Zone> findByTenantIdAndEnvironmentIdOrderBySortOrderAscIdAsc(Long tenantId, Long environmentId);
  Optional<Zone> findByTenantIdAndId(Long tenantId, Long id);

  @Query("""
      select lower(zone.name) from Zone zone where zone.tenantId = :tenant and zone.environmentId = :environment
        and lower(zone.name) in :names
      """)
  Set<String> findImportNameConflicts(@Param("tenant") long tenantId, @Param("environment") long environmentId,
      @Param("names") Set<String> names);

  @Query("""
      select zone from Zone zone
      where zone.tenantId = :tenant and zone.gameId = :game and zone.enabled = true
        and (:environment is null or zone.environmentId = :environment)
        and (:selectedZone is null or zone.id = :selectedZone)
        and (:id = zone.id or lower(zone.name) like :name escape '!')
      order by zone.sortOrder, zone.id
      """)
  List<Zone> searchForSelection(@Param("tenant") long tenantId, @Param("game") long gameId,
      @Param("environment") Long environmentId, @Param("selectedZone") Long zoneId, @Param("id") Long searchId,
      @Param("name") String namePattern, Pageable paging);

  @Lock(LockModeType.PESSIMISTIC_WRITE)
  @Query("select zone from Zone zone where zone.tenantId = :tenant and zone.id = :id")
  Optional<Zone> lockStatusTarget(@Param("tenant") long tenantId, @Param("id") long id);
}
