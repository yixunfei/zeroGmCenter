package com.gmweb.repo;

import com.gmweb.model.Mail;
import jakarta.persistence.LockModeType;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.*;
import org.springframework.data.repository.query.Param;
import org.springframework.transaction.annotation.Transactional;
import java.time.Instant;
import java.util.*;

public interface MailRepository extends JpaRepository<Mail, Long> {
  @Query("select m.id from Mail m where m.status = 'SCHEDULED' and m.scheduledAt <= :now "
      + "and (m.nextRetryAt is null or m.nextRetryAt <= :now) order by m.scheduledAt")
  List<Long> findDueIds(@Param("now") Instant now);

  @Transactional
  @Modifying
  @Query("update Mail m set m.status='DISPATCHING', m.dispatchStartedAt=:now, m.version=m.version+1 "
      + "where m.tenantId=:tenantId and m.id=:id and m.status='SCHEDULED' and m.scheduledAt<=:now "
      + "and (m.nextRetryAt is null or m.nextRetryAt<=:now)")
  int claim(@Param("tenantId") Long tenantId, @Param("id") Long id, @Param("now") Instant now);

  Optional<Mail> findByTenantIdAndId(Long tenantId, Long id);

  @Query("select m from Mail m where m.status='DISPATCHING' and m.dispatchStartedAt<=:cutoff order by m.dispatchStartedAt")
  List<Mail> interruptedDispatches(@Param("cutoff") Instant cutoff, Pageable page);

  @Lock(LockModeType.PESSIMISTIC_WRITE)
  @Query("select m from Mail m where m.tenantId = :tenantId and m.id = :id")
  Optional<Mail> lockForUpdate(@Param("tenantId") long tenantId, @Param("id") long id);

  List<Mail> findByTenantId(Long tenantId);
}
