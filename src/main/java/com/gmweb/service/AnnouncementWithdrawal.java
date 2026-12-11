package com.gmweb.service;

import com.gmweb.model.Announcement;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import org.springframework.stereotype.Service;

@Service
public class AnnouncementWithdrawal {
  private final AnnouncementSchedules schedules;
  private final OperationRemoteAdapters adapters;

  public AnnouncementWithdrawal(AnnouncementSchedules schedules, OperationRemoteAdapters adapters) {
    this.schedules = schedules;
    this.adapters = adapters;
  }

  public Announcement withdraw(UUID publicationId, String actor) {
    var start = schedules.claimWithdrawal(publicationId, adapters.announcementWithdrawalDestination(), actor);
    Announcement notice = start.notice();
    if (!start.claimed()) return notice;

    Map<?, ?> receipt = null;
    Instant expiry = notice.getScheduledExpireAt();
    Instant now = Instant.now();
    if ((expiry == null || expiry.isAfter(now)) && now.isBefore(notice.getWithdrawalStartedAt().plusSeconds(50))) {
      try {
        receipt = adapters.withdrawAnnouncement(Map.of("operationId", notice.getWithdrawalOperationId(),
            "announcementOperationId", notice.getDeliveryOperationId(), "tenantId", notice.getTenantId().toString()))
            .block(Duration.ofSeconds(8));
      } catch (RuntimeException unavailable) {
        // The durable attempt will wait for a verified receipt after an uncertain response.
      }
    }
    return schedules.settleWithdrawal(publicationId, actor, receipt);
  }
}
