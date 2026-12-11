package com.gmweb.repo;

import com.gmweb.model.FieldPolicy;
import java.util.Collection;
import java.util.List;
import java.util.Optional;

public interface FieldPolicyLookup {
  Optional<Long> findEnabledPolicyId(Long tenantId, String resourceKind, Collection<String> fieldNames);
  List<FieldPolicy> findByTenantIdAndResourceKindAndFieldNameInAndEnabledTrue(
      Long tenantId, String resourceKind, Collection<String> fieldNames);
}
