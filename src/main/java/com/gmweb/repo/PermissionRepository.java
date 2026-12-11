package com.gmweb.repo;
import com.gmweb.model.Permission; import org.springframework.data.jpa.repository.JpaRepository; import java.util.*;
public interface PermissionRepository extends JpaRepository<Permission,Long>{ Optional<Permission> findByPermissionKeyAndEnabledTrue(String key); }
