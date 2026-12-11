package com.gmweb.queryexecution;

import jakarta.persistence.LockModeType;
import java.time.Instant;
import java.util.*;
import org.springframework.data.domain.*;
import org.springframework.data.jpa.repository.*;
import org.springframework.data.repository.query.Param;

public interface DatasetJobRepository extends JpaRepository<DatasetJob, Long> {
  @Lock(LockModeType.PESSIMISTIC_WRITE)
  @Query("select j from DatasetJob j where j.id=:id")
  Optional<DatasetJob> lock(@Param("id") long id);

  Optional<DatasetJob> findByTenantIdAndOwnerAndRequestKey(long tenant, String owner, String key);

  /**
   * 租户内单行读取（R3 §4.3）。用单一 tenant 谓词取行，使“不存在”与“其他租户存在”在服务层
   * 不可区分；不得替换为 findById 后再比较 tenant。
   */
  Optional<DatasetJob> findByTenantIdAndId(long tenant, long id);

  Slice<DatasetJob> findByTenantIdAndGameIdAndOwnerOrderByIdDesc(
      long tenant, long game, String owner, Pageable page);

  // H20-EXPORT-APPROVAL-CLAIM-CLEANUP：旧候选（JVM Instant 判租约/无审批轴约束）已由
  // §9.3 数据库时钟谓词查询 DatasetJobApprovalSql.claimableIds 替换。

  boolean existsByScheduleIdAndStatusIn(long schedule, Collection<String> states);

  long countByTenantIdAndStatusIn(long tenant, Collection<String> states);

  List<DatasetJob> findByStatusAndExpiresAtBefore(String status, Instant now, Pageable page);

  boolean existsByArtifactKey(String key);
}
