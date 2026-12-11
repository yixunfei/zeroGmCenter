package com.gmweb.repo;

import com.gmweb.model.RedeemCode;
import jakarta.persistence.LockModeType;
import java.util.List;
import java.util.Optional;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface RedeemCodeRepository extends JpaRepository<RedeemCode, Long> {
  Optional<RedeemCode> findByTenantIdAndCode(Long tenantId, String code);
  List<RedeemCode> findByTenantId(Long tenantId);
  List<RedeemCode> findByTenantIdAndBatchName(Long tenantId, String batchName);
  List<RedeemCode> findByTenantIdAndBatchId(Long tenantId, Long batchId);
  long countByTenantIdAndBatchIdAndRedeemedTrue(Long tenantId, Long batchId);

  @Query("""
      select code from RedeemCode code where code.tenantId = :tenant
        and (:batchId is null or code.batchId = :batchId) and (:name is null or code.batchName = :name)
        and not exists (select b.id from RedeemCodeBatch b where b.tenantId = :tenant
          and b.id = code.batchId and b.gameEnvironmentId is not null)
      """)
  List<RedeemCode> legacyCodes(@Param("tenant") long tenant, @Param("batchId") Long batchId, @Param("name") String batchName);

  default List<RedeemCode> findByBatchId(Long batchId) {
    return findByTenantIdAndBatchId(1L, batchId);
  }

  @Query("select code.id as id, code.batchId as batchId from RedeemCode code where code.tenantId = :tenant and code.code = :value")
  Optional<CodeLocation> locate(@Param("tenant") long tenant, @Param("value") String value);

  @Lock(LockModeType.PESSIMISTIC_WRITE)
  @Query("select code from RedeemCode code where code.tenantId = :tenant and code.id = :id and code.batchId = :batch")
  Optional<RedeemCode> lockCode(@Param("tenant") long tenant, @Param("id") long id, @Param("batch") long batch);

  interface CodeLocation {
    Long getId();
    Long getBatchId();
  }
}
