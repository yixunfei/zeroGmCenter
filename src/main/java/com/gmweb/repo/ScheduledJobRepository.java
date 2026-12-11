package com.gmweb.repo;

import com.gmweb.model.ScheduledJob;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface ScheduledJobRepository extends JpaRepository<ScheduledJob, Long> {
  List<ScheduledJob> findByTenantIdOrderByJobKeyAsc(Long tenantId);
  Optional<ScheduledJob> findByTenantIdAndId(Long tenantId, Long id);
  Optional<ScheduledJob> findByTenantIdAndJobKey(Long tenantId, String jobKey);
  @Query("select j from ScheduledJob j where j.enabled = true and j.status = 'ACTIVE' and j.nextRunAt is not null and j.nextRunAt <= :now order by j.nextRunAt")
  List<ScheduledJob> findDue(@Param("now") Instant now);

  @org.springframework.transaction.annotation.Transactional
  @org.springframework.data.jpa.repository.Modifying
  @Query("update ScheduledJob j set j.nextRunAt = :next, j.version = j.version + 1 "
      + "where j.id = :id and j.enabled = true and j.status = 'ACTIVE' and j.nextRunAt = :due")
  int claimDue(@Param("id") Long id, @Param("due") Instant due, @Param("next") Instant next);
}
