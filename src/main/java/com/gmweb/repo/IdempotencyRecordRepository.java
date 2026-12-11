package com.gmweb.repo;

import com.gmweb.model.IdempotencyRecord;
import org.springframework.data.jpa.repository.JpaRepository;
import java.util.Optional;

public interface IdempotencyRecordRepository extends JpaRepository<IdempotencyRecord, Long> {
  Optional<IdempotencyRecord> findByTenantIdAndIdempotencyKey(Long tenantId, String key);
}
