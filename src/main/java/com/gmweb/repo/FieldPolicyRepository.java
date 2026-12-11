package com.gmweb.repo;

import com.gmweb.model.FieldPolicy;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
import java.util.Optional;

public interface FieldPolicyRepository extends JpaRepository<FieldPolicy, Long>, FieldPolicyLookup {
  List<FieldPolicy> findByTenantIdAndResourceKindAndEnabledTrue(Long tenantId, String resourceKind);
  Optional<FieldPolicy> findByTenantIdAndResourceKindAndFieldName(Long tenantId, String resourceKind, String fieldName);
  List<FieldPolicy> findByTenantIdOrderByResourceKindAscFieldNameAsc(Long tenantId);
}
