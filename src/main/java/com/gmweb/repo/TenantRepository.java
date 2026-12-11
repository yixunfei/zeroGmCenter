package com.gmweb.repo;

import com.gmweb.model.Tenant;
import org.springframework.data.jpa.repository.JpaRepository;
import java.util.Optional;

public interface TenantRepository extends JpaRepository<Tenant, Long> {
  Optional<Tenant> findByTenantKey(String tenantKey);
}
