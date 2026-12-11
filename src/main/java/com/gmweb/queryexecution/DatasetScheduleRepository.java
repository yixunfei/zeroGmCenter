package com.gmweb.queryexecution;

import jakarta.persistence.LockModeType;
import java.time.Instant;
import java.util.*;
import org.springframework.data.domain.*;
import org.springframework.data.jpa.repository.*;
import org.springframework.data.repository.query.Param;

public interface DatasetScheduleRepository extends JpaRepository<DatasetSchedule, Long> {
  @Lock(LockModeType.PESSIMISTIC_WRITE)
  @Query("select s from DatasetSchedule s where s.id=:id")
  Optional<DatasetSchedule> lock(@Param("id") long id);

  List<DatasetSchedule> findByTenantIdAndGameIdAndOwnerOrderByIdDesc(
      long tenant, long game, String owner);

  List<DatasetSchedule> findByEnabledTrueAndNextRunAtLessThanEqualOrderByNextRunAtAsc(
      Instant now, Pageable page);

  long countByTenantIdAndOwner(long tenant, String owner);
}
