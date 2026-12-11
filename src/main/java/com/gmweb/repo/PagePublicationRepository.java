package com.gmweb.repo;

import com.gmweb.model.PagePublication;
import java.util.Optional;
import org.springframework.data.jpa.repository.JpaRepository;

public interface PagePublicationRepository extends JpaRepository<PagePublication, Long> {
  Optional<PagePublication> findByTenantIdAndRoute(long tenantId, String route);
}
