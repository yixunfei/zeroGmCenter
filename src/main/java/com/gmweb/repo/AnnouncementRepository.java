package com.gmweb.repo;

import com.gmweb.model.Announcement;
import jakarta.persistence.LockModeType;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;

public interface AnnouncementRepository extends JpaRepository<Announcement, Long> {
  List<Announcement> findByTenantId(Long tenantId);
  List<Announcement> findByTenantIdAndScheduledPublishAtIsNull(Long tenantId);
  Optional<Announcement> findByTenantIdAndId(Long tenantId, Long id);
  Optional<Announcement> findByTenantIdAndDeliveryOperationId(long tenantId, String operationId);

  @Lock(LockModeType.PESSIMISTIC_WRITE)
  @Query("select notice from Announcement notice where notice.id=:id")
  Optional<Announcement> lockDelivery(long id);

  @Lock(LockModeType.PESSIMISTIC_WRITE)
  @Query("select notice from Announcement notice where notice.tenantId=:tenantId and notice.deliveryOperationId=:operationId")
  Optional<Announcement> lockSchedule(long tenantId, String operationId);

  @Query("select notice.id from Announcement notice where notice.status='SCHEDULED' "
      + "and notice.scheduledPublishAt<=:now order by notice.scheduledPublishAt, notice.id")
  List<Long> dueSchedules(Instant now, Pageable limit);

  @Query("select notice.id from Announcement notice where notice.status='DISPATCHING' "
      + "and notice.dispatchStartedAt<=:cutoff order by notice.dispatchStartedAt, notice.id")
  List<Long> interruptedSchedules(Instant cutoff, Pageable limit);

  @Query("select notice.id from Announcement notice where notice.withdrawalStatus='DISPATCHING' "
      + "and notice.withdrawalStartedAt<=:cutoff order by notice.withdrawalStartedAt, notice.id")
  List<Long> interruptedWithdrawals(Instant cutoff, Pageable limit);

  @Query("select notice.id from Announcement notice where notice.status='PUBLISHED' "
      + "and notice.scheduledExpireAt<=:now order by notice.scheduledExpireAt, notice.id")
  List<Long> expiredSchedules(Instant now, Pageable limit);
}
