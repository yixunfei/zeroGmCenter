package com.gmweb.repo;

import com.gmweb.model.OperationApproval;
import org.springframework.data.jpa.repository.JpaRepository;
import java.util.List;
import java.util.Optional;

public interface OperationApprovalRepository extends JpaRepository<OperationApproval, Long> {
  Optional<OperationApproval> findByTenantIdAndId(Long tenantId, Long id);
  Optional<OperationApproval> findByTenantIdAndIdempotencyKey(Long tenantId, String key);
  List<OperationApproval> findByTenantIdOrderByCreatedAtDesc(Long tenantId);
  List<OperationApproval> findByTenantIdAndStatusOrderByCreatedAtDesc(Long tenantId, String status);
}
