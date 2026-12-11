package com.gmweb.repo;

import com.gmweb.model.LegacyExportArtifactFact;
import java.util.Optional;
import org.springframework.data.jpa.repository.JpaRepository;

/**
 * The single storage access point for legacy artifact facts.
 *
 * <p>Only the completion transaction writes; a future download slice reads. The
 * {@code (tenant_id, export_job_id)} unique constraint, not an application pre-check, decides which
 * concurrent completion wins.
 */
public interface LegacyExportArtifactFactRepository
    extends JpaRepository<LegacyExportArtifactFact, Long> {
  Optional<LegacyExportArtifactFact> findByTenantIdAndExportJobId(Long tenantId, Long exportJobId);

  boolean existsByTenantIdAndExportJobId(Long tenantId, Long exportJobId);
}
