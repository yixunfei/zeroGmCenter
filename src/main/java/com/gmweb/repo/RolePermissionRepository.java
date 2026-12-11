package com.gmweb.repo;
import com.gmweb.model.RolePermission; import org.springframework.data.jpa.repository.JpaRepository; import java.util.*;
public interface RolePermissionRepository extends JpaRepository<RolePermission,Long>{ List<RolePermission> findByRoleId(Long roleId); }
