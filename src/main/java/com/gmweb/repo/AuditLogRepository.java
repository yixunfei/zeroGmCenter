package com.gmweb.repo;

import com.gmweb.model.AuditLog;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.List;

public interface AuditLogRepository extends JpaRepository<AuditLog, Long> {
  @Query("""
      select a from AuditLog a
      where a.tenantId = :tenantId
      order by a.createdAt desc, a.id desc
      """)
  List<AuditLog> findByTenantIdOrderByCreatedAtDesc(@Param("tenantId") Long tenantId);

  long countByTenantId(Long tenantId);

  /**
   * Tenant-scoped audit search. Every filter is optional; the tenant predicate is not,
   * so a caller can never widen the search to another tenant.
   */
  @Query("""
      select a from AuditLog a
      where a.tenantId = :tenantId
        and (:actor is null or a.operator = :actor)
        and (:action is null or a.action = :action)
        and (:target is null or a.target like concat('%', :target, '%'))
        and (:result is null or a.detail like concat('%', :result, '%'))
        and (:traceId is null or a.traceId = :traceId)
      order by a.createdAt desc, a.id desc
      """)
  List<AuditLog> search(@Param("tenantId") Long tenantId, @Param("actor") String actor,
      @Param("action") String action, @Param("target") String target, @Param("result") String result,
      @Param("traceId") String traceId);
}
