package com.gmweb.repo;
import com.gmweb.model.TenantMember; import org.springframework.data.jpa.repository.JpaRepository; import java.util.*;
public interface TenantMemberRepository extends JpaRepository<TenantMember,Long>{
  Optional<TenantMember> findByTenantIdAndUserIdAndEnabledTrue(Long tenantId,Long userId);
  Optional<TenantMember> findByUserIdAndEnabledTrue(Long userId);
  Optional<TenantMember> findByTenantIdAndUserId(Long tenantId,Long userId);
  List<TenantMember> findByTenantId(Long tenantId);
  long countByTenantIdAndEnabledTrue(Long tenantId);
}
