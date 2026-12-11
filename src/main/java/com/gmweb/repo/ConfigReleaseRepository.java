package com.gmweb.repo;

import com.gmweb.model.ConfigRelease;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.*;

public interface ConfigReleaseRepository extends JpaRepository<ConfigRelease, Long> {
  Optional<ConfigRelease> findByTenantIdAndId(Long tenantId, Long id);
  Optional<ConfigRelease> findByTenantIdAndReleaseKey(Long tenantId, String releaseKey);
  List<ConfigRelease> findByTenantIdOrderByCreatedAtDesc(Long tenantId);
}
