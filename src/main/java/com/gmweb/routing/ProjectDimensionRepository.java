package com.gmweb.routing;

import java.util.*;
import org.springframework.data.jpa.repository.JpaRepository;

public interface ProjectDimensionRepository extends JpaRepository<ProjectDimension, Long> {
  List<ProjectDimension> findByTenantIdAndGameId(long tenant, long game);
  boolean existsByTenantIdAndGameIdAndKindAndKey(long tenant, long game, String kind, String key);
}
