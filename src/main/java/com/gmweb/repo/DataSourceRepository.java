package com.gmweb.repo;

import com.gmweb.model.DataSource;
import jakarta.persistence.LockModeType;
import java.time.Instant;
import java.util.*;
import org.springframework.data.jpa.repository.*;
import org.springframework.transaction.annotation.Transactional;

public interface DataSourceRepository extends JpaRepository<DataSource, Long> {
  long countByConnectionId(Long connectionId);
  List<DataSource> findByTenantId(Long tenantId);
  Optional<DataSource> findByTenantIdAndId(Long tenantId, Long id);
  Optional<DataSource> findByTenantIdAndName(Long tenantId, String name);

  @Lock(LockModeType.PESSIMISTIC_WRITE)
  @Query("select source from DataSource source where source.tenantId=:tenant and source.id=:id")
  Optional<DataSource> lockByTenantAndId(long tenant, long id);

  @Modifying @Transactional
  @Query("update DataSource d set d.lastTestedAt=:time, d.lastTestSuccess=:success, d.lastTestError=:error where d.tenantId=:tenant and d.id=:id and d.configVersion=:version")
  int updateManagedHealth(long tenant, long id, long version, Instant time, Boolean success, String error);

  /** Atomic credential swap guarded by the current config version; bumps the version exactly once. */
  @Modifying @Transactional
  @Query("update DataSource d set d.encryptedPassword=:secret, d.lastTestedAt=:time, d.lastTestSuccess=true, d.lastTestError=null, d.configVersion=d.configVersion+1 where d.tenantId=:tenant and d.id=:id and d.configVersion=:version")
  int rotatePassword(long tenant, long id, long version, String secret, Instant time);
}
