package com.gmweb.repo;

import com.gmweb.model.ConnectorBinding;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.*;

public interface ConnectorBindingRepository extends JpaRepository<ConnectorBinding, Long> {
  Optional<ConnectorBinding> findByTenantIdAndId(Long tenantId, Long id);
  Optional<ConnectorBinding> findByTenantIdAndBindingKey(Long tenantId, String bindingKey);
  List<ConnectorBinding> findByTenantIdOrderByBindingKeyAsc(Long tenantId);
  List<ConnectorBinding> findByTenantIdAndGameId(Long tenantId, Long gameId);
}
