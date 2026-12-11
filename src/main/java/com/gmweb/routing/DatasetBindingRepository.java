package com.gmweb.routing;

import java.util.*;
import org.springframework.data.jpa.repository.JpaRepository;

public interface DatasetBindingRepository extends JpaRepository<DatasetBinding, Long> {
  List<DatasetBinding> findByTenantIdAndDatasetIdOrderByIdAsc(long tenant, long dataset);
  List<DatasetBinding> findByTenantIdAndDataSourceIdOrderByIdAsc(long tenant, long source);
  Optional<DatasetBinding> findByTenantIdAndId(long tenant, long id);
  boolean existsByTenantIdAndDataSourceId(long tenant, long source);
}
