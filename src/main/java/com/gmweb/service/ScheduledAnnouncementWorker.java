package com.gmweb.service;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.gmweb.repo.AnnouncementRepository;
import com.gmweb.service.AnnouncementSchedules.Delivery;
import com.gmweb.service.AnnouncementSchedules.DispatchResult;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import org.springframework.data.domain.PageRequest;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
public class ScheduledAnnouncementWorker {
  private static final PageRequest DUE_BATCH = PageRequest.of(0, 10);
  private static final PageRequest MAINTENANCE_BATCH = PageRequest.of(0, 50);
  private final AnnouncementRepository notices;
  private final AnnouncementSchedules schedules;
  private final OperationRemoteAdapters adapters;
  private final ObjectMapper mapper;

  public ScheduledAnnouncementWorker(AnnouncementRepository notices, AnnouncementSchedules schedules,
      OperationRemoteAdapters adapters, ObjectMapper mapper) {
    this.notices = notices;
    this.schedules = schedules;
    this.adapters = adapters;
    this.mapper = mapper;
  }

  @Scheduled(fixedDelayString = "${announcement.scheduler.fixed-delay-ms:1000}",
      initialDelayString = "${announcement.scheduler.initial-delay-ms:1000}")
  public void poll() {
    Instant now = Instant.now();
    Instant cutoff = now.minusSeconds(60);
    for (long id : notices.interruptedSchedules(cutoff, MAINTENANCE_BATCH)) schedules.recover(id, cutoff);
    for (long id : notices.interruptedWithdrawals(cutoff, MAINTENANCE_BATCH)) schedules.recoverWithdrawal(id, cutoff);
    for (long id : notices.expiredSchedules(now, MAINTENANCE_BATCH)) schedules.expire(id, now);
    for (long id : notices.dueSchedules(now, DUE_BATCH)) {
      Delivery delivery = schedules.claim(id, Instant.now());
      if (delivery == null) continue;
      DispatchResult result = dispatch(delivery);
      schedules.complete(delivery, Instant.now(), result);
    }
  }

  private DispatchResult dispatch(Delivery delivery) {
    if (delivery.expireAt() != null && !delivery.expireAt().isAfter(Instant.now())) return DispatchResult.WINDOW_ENDED;
    if (Duration.between(delivery.startedAt(), Instant.now()).compareTo(Duration.ofSeconds(50)) >= 0)
      return DispatchResult.DELIVERY_UNCERTAIN;
    try {
      Map<String, Object> body = mapper.readValue(delivery.payload(), new TypeReference<>() {});
      Map<?, ?> receipt = adapters.scheduledAnnouncement(body, delivery.operationId(), delivery.destination())
          .block(Duration.ofSeconds(8));
      return AnnouncementReceipt.confirms(receipt, delivery.operationId(), delivery.expireAt())
          ? DispatchResult.ACKNOWLEDGED : DispatchResult.RECEIPT_INVALID;
    } catch (IllegalArgumentException invalid) {
      return DispatchResult.DESTINATION_INVALID;
    } catch (Exception unavailable) {
      return DispatchResult.DELIVERY_UNCERTAIN;
    }
  }

}
