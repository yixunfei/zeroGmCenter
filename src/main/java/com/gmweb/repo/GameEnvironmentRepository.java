package com.gmweb.repo;

import com.gmweb.model.GameEnvironment;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import java.util.*;

public interface GameEnvironmentRepository extends JpaRepository<GameEnvironment, Long> {
  List<GameEnvironment> findByTenantIdAndGameIdOrderByIdAsc(Long tenantId, Long gameId);
  List<GameEnvironment> findByTenantIdOrderByIdAsc(Long tenantId);
  Optional<GameEnvironment> findByTenantIdAndId(Long tenantId, Long id);
  @Lock(LockModeType.PESSIMISTIC_READ)
  @Query("select e from GameEnvironment e where e.tenantId = :tenant and e.id = :id")
  Optional<GameEnvironment> lockForZoneImport(@Param("tenant") long tenantId, @Param("id") long id);
  Optional<GameEnvironment> findByTenantIdAndGameIdAndEnvironmentKey(Long tenantId, Long gameId, String environmentKey);
  long countByTenantId(Long tenantId);
  long countByTenantIdAndDataSourceId(Long tenantId, Long dataSourceId);
}
