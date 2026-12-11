package com.gmweb.repo;
import com.gmweb.model.*;
import org.springframework.data.jpa.repository.JpaRepository;
import java.util.*;
public interface ModuleApiBindingRepository extends JpaRepository<ModuleApiBinding,Long>{
 long countByApiDefinitionId(Long apiDefinitionId);
 List<ModuleApiBinding> findByModuleKey(String moduleKey);
 List<ModuleApiBinding> findByTenantId(Long tenantId);
 List<ModuleApiBinding> findByTenantIdAndModuleKey(Long tenantId,String moduleKey);
 Optional<ModuleApiBinding> findByTenantIdAndId(Long tenantId,Long id);
 List<ModuleApiBinding> findByApiDefinitionId(Long apiDefinitionId);
}
