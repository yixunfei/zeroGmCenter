package com.gmweb.routing;

import java.util.*;
import org.springframework.data.jpa.repository.JpaRepository;

public interface DatasetRouteRepository extends JpaRepository<DatasetRoute, Long> {
  List<DatasetRoute> findByTenantIdAndDatasetIdOrderByPriorityAsc(long tenant, long dataset);
  Optional<DatasetRoute> findByTenantIdAndId(long tenant, long id);
  boolean existsByTenantIdAndBindingId(long tenant, long binding);
}
