package com.gmweb.repo;

import com.gmweb.model.DataSourceRoute;
import java.util.List;
import java.util.Optional;
import java.util.Collection;
import org.springframework.data.jpa.repository.JpaRepository;

public interface DataSourceRouteRepository extends JpaRepository<DataSourceRoute, Long> {
  List<DataSourceRoute> findByTenantIdOrderByIdAsc(Long tenantId);

  List<DataSourceRoute> findByTenantIdAndPurposeOrderByPriorityAsc(Long tenantId, String purpose);

  List<DataSourceRoute> findByTenantIdAndGameIdOrderByIdAsc(Long tenantId, Long gameId);

  List<DataSourceRoute> findByTenantIdAndDataSourceIdOrderByIdAsc(Long tenantId, Long dataSourceId);

  long countByTenantIdAndDataSourceId(Long tenantId, Long dataSourceId);

  long countByTenantIdAndDataSourceIdAndPurpose(Long tenantId, Long dataSourceId, String purpose);

  List<DataSourceRoute> findByTenantIdAndPurposeAndZoneIdInOrderByIdAsc(
      Long tenantId, String purpose, Collection<Long> zoneIds);

  Optional<DataSourceRoute> findByTenantIdAndId(Long tenantId, Long id);

  boolean existsByTenantIdAndGameIdAndEnvironmentIdAndZoneIdAndPurposeAndRole(Long tenantId, Long gameId,
      Long environmentId, Long zoneId, String purpose, String role);

  long countByTenantId(Long tenantId);
}
