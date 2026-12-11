package com.gmweb.repo;

import com.gmweb.model.PlayerItemGrantBatch;
import jakarta.persistence.LockModeType;
import java.util.Optional;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface PlayerItemGrantBatchRepository extends JpaRepository<PlayerItemGrantBatch, Long> {
  Optional<PlayerItemGrantBatch> findByTenantIdAndId(long tenant, long id);
  Optional<PlayerItemGrantBatch> findByTenantIdAndIdempotencyKey(long tenant, String key);

  @Lock(LockModeType.PESSIMISTIC_WRITE)
  @Query("select b from PlayerItemGrantBatch b where b.tenantId = :tenant and b.id = :id")
  Optional<PlayerItemGrantBatch> lockBatch(@Param("tenant") long tenant, @Param("id") long id);
}
