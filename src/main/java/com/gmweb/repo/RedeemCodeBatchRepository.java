package com.gmweb.repo;

import com.gmweb.model.RedeemCodeBatch;
import jakarta.persistence.LockModeType;
import java.util.List;
import java.util.Optional;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface RedeemCodeBatchRepository extends JpaRepository<RedeemCodeBatch, Long> {
  List<RedeemCodeBatch> findByTenantIdOrderByIdDesc(Long tenantId);
  Optional<RedeemCodeBatch> findByTenantIdAndIdempotencyKey(Long tenantId, String key);
  Optional<RedeemCodeBatch> findByTenantIdAndId(Long tenantId, Long id);

  default Optional<RedeemCodeBatch> findByIdempotencyKey(String key) {
    return findByTenantIdAndIdempotencyKey(1L, key);
  }

  @Lock(LockModeType.PESSIMISTIC_WRITE)
  @Query("select batch from RedeemCodeBatch batch where batch.tenantId = :tenant and batch.id = :id")
  Optional<RedeemCodeBatch> lockBatch(@Param("tenant") long tenant, @Param("id") long id);
}
