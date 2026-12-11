package com.gmweb.repo;
import com.gmweb.model.Role; import org.springframework.data.jpa.repository.JpaRepository; import java.util.*;
public interface RoleRepository extends JpaRepository<Role,Long>{ Optional<Role> findByIdentityKeyAndEnabledTrue(String key); List<Role> findByTenantIdIsNullOrTenantId(Long tenantId); Optional<Role> findByRoleKeyAndTenantIdIsNull(String roleKey); }
