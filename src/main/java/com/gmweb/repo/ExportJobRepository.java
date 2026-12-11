package com.gmweb.repo;

import com.gmweb.model.ExportJob;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.*;

public interface ExportJobRepository extends JpaRepository<ExportJob, Long>, ExportJobClaimRepository {
  Optional<ExportJob> findByTenantIdAndId(Long tenantId, Long id);
  Optional<ExportJob> findByTenantIdAndRequestKey(Long tenantId, String requestKey);
  List<ExportJob> findByTenantIdOrderByCreatedAtDesc(Long tenantId);
  List<ExportJob> findByTenantIdAndStatusOrderByCreatedAtDesc(Long tenantId, String status);
  List<ExportJob> findByStatus(String status);

}
