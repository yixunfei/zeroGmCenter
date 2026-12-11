package com.gmweb.repo;
import com.gmweb.model.ResourceScope; import org.springframework.data.jpa.repository.JpaRepository; import java.util.*;
public interface ResourceScopeRepository extends JpaRepository<ResourceScope,Long>{ Optional<ResourceScope> findByTenantIdAndScopeTypeAndScopeKeyAndEnabledTrue(Long tenantId,String type,String key); }
