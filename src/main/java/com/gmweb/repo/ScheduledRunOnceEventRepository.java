package com.gmweb.repo;

import com.gmweb.model.ScheduledRunOnceEvent;
import java.util.List;
import org.springframework.data.jpa.repository.JpaRepository;

public interface ScheduledRunOnceEventRepository extends JpaRepository<ScheduledRunOnceEvent, Long> {
  List<ScheduledRunOnceEvent> findByTenantIdAndRunId(Long tenantId, Long runId);
}
