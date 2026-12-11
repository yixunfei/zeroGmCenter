package com.gmweb.routing;

import jakarta.persistence.LockModeType;
import java.util.*;
import org.springframework.data.jpa.repository.*;

public interface DatasetRepository extends JpaRepository<Dataset, Long> {
  List<Dataset> findByTenantIdAndGameIdOrderByIdAsc(long tenant, long game);
  Optional<Dataset> findByTenantIdAndId(long tenant, long id);
  boolean existsByTenantIdAndGameIdAndKey(long tenant, long game, String key);
  @Lock(LockModeType.PESSIMISTIC_WRITE)
  @Query("select d from Dataset d where d.tenantId=:tenant and d.id=:id")
  Optional<Dataset> lock(long tenant, long id);
}
