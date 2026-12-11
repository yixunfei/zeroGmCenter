package com.gmweb.repo;

import com.gmweb.model.SavedView;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.*;

public interface SavedViewRepository extends JpaRepository<SavedView, Long> {
  Optional<SavedView> findByTenantIdAndQueryKeyAndViewKey(Long tenantId, String queryKey, String viewKey);
  List<SavedView> findByTenantIdAndQueryKeyOrderByViewKeyAsc(Long tenantId, String queryKey);
  Optional<SavedView> findByTenantIdAndId(Long tenantId, Long id);
}
