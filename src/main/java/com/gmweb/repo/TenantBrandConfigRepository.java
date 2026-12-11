package com.gmweb.repo;
import com.gmweb.model.TenantBrandConfig; import org.springframework.data.jpa.repository.JpaRepository; import java.util.Optional;
public interface TenantBrandConfigRepository extends JpaRepository<TenantBrandConfig,Long>{ Optional<TenantBrandConfig> findByTenantId(Long tenantId); }
