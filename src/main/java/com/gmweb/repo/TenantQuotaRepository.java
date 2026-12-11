package com.gmweb.repo;

import com.gmweb.model.TenantQuota;
import java.util.*;
import org.springframework.data.jpa.repository.JpaRepository;

public interface TenantQuotaRepository extends JpaRepository<TenantQuota, Long> {
  List<TenantQuota> findByTenantIdOrderByQuotaKeyAsc(Long tenantId);

  Optional<TenantQuota> findByTenantIdAndQuotaKey(Long tenantId, String quotaKey);

  @org.springframework.data.jpa.repository.Query(
      value =
          "select coalesce(sum(used_rows),0) from dataset_export_usage where tenant_id=:tenant and"
              + " usage_day=:day",
      nativeQuery = true)
  long exportUsage(
      @org.springframework.data.repository.query.Param("tenant") long tenant,
      @org.springframework.data.repository.query.Param("day") String day);
}
