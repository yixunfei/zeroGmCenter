package com.gmweb.repo;

import com.gmweb.model.RedeemClaim;
import jakarta.persistence.LockModeType;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface RedeemClaimRepository extends JpaRepository<RedeemClaim, Long> {
  Optional<RedeemClaim> findByTenantIdAndEnvironmentIdAndRequestKeyHash(long tenant, long environment, String key);

  Optional<RedeemClaim> findByTenantIdAndId(long tenant, long id);

  @Lock(LockModeType.PESSIMISTIC_WRITE)
  @Query("select claim from RedeemClaim claim where claim.tenantId = :tenant and claim.id = :id")
  Optional<RedeemClaim> lockClaim(@Param("tenant") long tenant, @Param("id") long id);

  long countByTenantIdAndCodeIdAndPlayerKeyAndStatusNot(long tenant, long code, String player, String excludedStatus);

  @Query("""
      select claim.id as id, claim.tenantId as tenantId from RedeemClaim claim
      where claim.status = 'RESERVED' and claim.id > :after order by claim.id
      """)
  List<WorkItem> pendingDelivery(@Param("after") long afterId, Pageable page);

  @Query("""
      select claim.id as id, claim.tenantId as tenantId from RedeemClaim claim
      where claim.id > :after and (claim.status = 'UNKNOWN'
        or (claim.status = 'DISPATCHING' and claim.dispatchedAt <= :cutoff))
      order by claim.id
      """)
  List<WorkItem> pendingReconciliation(@Param("after") long afterId, @Param("cutoff") Instant cutoff, Pageable page);

  interface WorkItem {
    Long getId();
    Long getTenantId();
  }
}
