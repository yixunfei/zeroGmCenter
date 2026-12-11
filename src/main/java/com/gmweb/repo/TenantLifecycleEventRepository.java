package com.gmweb.repo;

import com.gmweb.model.TenantLifecycleEvent;
import org.springframework.data.jpa.repository.JpaRepository;
import java.util.*;

public interface TenantLifecycleEventRepository extends JpaRepository<TenantLifecycleEvent, Long> {
  List<TenantLifecycleEvent> findByTenantIdOrderByIdDesc(Long tenantId);
}
