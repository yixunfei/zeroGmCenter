package com.gmweb.repo;

import com.gmweb.model.CommandDefinition;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.*;

public interface CommandDefinitionRepository extends JpaRepository<CommandDefinition, Long> {
  Optional<CommandDefinition> findByTenantIdAndId(Long tenantId, Long id);
  Optional<CommandDefinition> findByTenantIdAndCommandKey(Long tenantId, String commandKey);
  List<CommandDefinition> findByTenantIdOrderByCommandKeyAsc(Long tenantId);
  List<CommandDefinition> findByTenantIdAndStatus(Long tenantId, String status);
}
