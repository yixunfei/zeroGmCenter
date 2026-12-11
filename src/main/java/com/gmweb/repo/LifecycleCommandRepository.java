package com.gmweb.repo;

import com.gmweb.model.LifecycleCommand;
import org.springframework.data.jpa.repository.JpaRepository;
import java.util.*;

public interface LifecycleCommandRepository extends JpaRepository<LifecycleCommand, Long> {
  Optional<LifecycleCommand> findByTenantIdAndId(Long tenantId, Long id);
  Optional<LifecycleCommand> findByTenantIdAndCommandKey(Long tenantId, String commandKey);
  List<LifecycleCommand> findByTenantIdOrderByCreatedAtDesc(Long tenantId);
  List<LifecycleCommand> findByTenantIdAndStatusOrderByCreatedAtDesc(Long tenantId, String status);
  List<LifecycleCommand> findByStatus(String status);
}
