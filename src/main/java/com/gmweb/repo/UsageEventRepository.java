package com.gmweb.repo;

import com.gmweb.model.UsageEvent;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.Instant;
import java.util.*;

public interface UsageEventRepository extends JpaRepository<UsageEvent, Long> {
  List<UsageEvent> findByTenantIdOrderByRecordedAtDesc(Long tenantId);

  @Query("select coalesce(sum(u.quantity), 0) from UsageEvent u where u.tenantId = :tenantId and u.usageKey = :usageKey and u.recordedAt >= :from")
  long sumSince(@Param("tenantId") Long tenantId, @Param("usageKey") String usageKey, @Param("from") Instant from);

  @Query("select u.usageKey, coalesce(sum(u.quantity), 0) from UsageEvent u where u.tenantId = :tenantId and u.recordedAt >= :from group by u.usageKey order by u.usageKey")
  List<Object[]> summarizeSince(@Param("tenantId") Long tenantId, @Param("from") Instant from);

  @Query("select u from UsageEvent u where u.tenantId = :tenantId and u.recordedAt >= :from order by u.recordedAt asc")
  List<UsageEvent> findForBilling(@Param("tenantId") Long tenantId, @Param("from") Instant from);
}
