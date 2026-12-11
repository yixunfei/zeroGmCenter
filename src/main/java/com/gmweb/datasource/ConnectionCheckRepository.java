package com.gmweb.datasource;

import java.util.List;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.transaction.annotation.Transactional;

public interface ConnectionCheckRepository extends JpaRepository<ConnectionCheck, Long> {
  int HISTORY_RETENTION = 50;
  List<ConnectionCheck> findTop20ByTenantIdAndDataSourceIdOrderByIdDesc(long tenantId, long sourceId);
  List<ConnectionCheck> findTop50ByTenantIdAndDataSourceIdOrderByIdDesc(long tenantId, long sourceId);
  long countByTenantIdAndDataSourceId(long tenantId, long sourceId);
  @Transactional void deleteByTenantIdAndDataSourceIdAndIdLessThan(long tenantId, long sourceId, long thresholdId);
  @Transactional void deleteByTenantIdAndDataSourceId(long tenantId, long sourceId);
  /** Keeps only the newest HISTORY_RETENTION checks for a connection so persisted history cannot grow without bound. */
  default void trimToRetention(long tenantId, long sourceId) {
    List<ConnectionCheck> latest = findTop50ByTenantIdAndDataSourceIdOrderByIdDesc(tenantId, sourceId);
    if (latest.size() >= HISTORY_RETENTION)
      deleteByTenantIdAndDataSourceIdAndIdLessThan(tenantId, sourceId, latest.get(HISTORY_RETENTION - 1).getId());
  }
}
