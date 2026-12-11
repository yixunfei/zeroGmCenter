package com.gmweb.service;

import com.gmweb.model.Announcement;
import com.gmweb.repo.AnnouncementRepository;
import com.gmweb.security.TenantContext;
import com.gmweb.web.OperationConflictException;
import java.time.Duration;
import java.util.Map;
import java.util.UUID;
import org.springframework.stereotype.Service;

@Service
public class AnnouncementReceiptReview {
  private final AnnouncementRepository notices;
  private final AnnouncementSchedules schedules;
  private final OperationRemoteAdapters adapters;

  public AnnouncementReceiptReview(AnnouncementRepository notices, AnnouncementSchedules schedules, OperationRemoteAdapters adapters) {
    this.notices = notices;
    this.schedules = schedules;
    this.adapters = adapters;
  }

  public Announcement reconcile(UUID operationId, String actor) {
    long tenant = TenantContext.require();
    Announcement notice = notices.findByTenantIdAndDeliveryOperationId(tenant, operationId.toString())
        .orElseThrow(() -> new IllegalArgumentException("找不到定时公告"));
    boolean withdrawal = "MANUAL_REVIEW".equals(notice.getWithdrawalStatus());
    if (!withdrawal && !"MANUAL_REVIEW".equals(notice.getStatus())) return notice;
    if (!notice.isReceiptLookupAvailable()) throw new OperationConflictException("该公告尚未配置远端回执查询");
    if (!notice.getReceiptDestination().equals(adapters.announcementReceiptDestination()))
      throw new OperationConflictException("公告回执查询地址已变更");

    Map<?, ?> response;
    try {
      UUID lookupId = withdrawal ? UUID.fromString(notice.getWithdrawalOperationId()) : operationId;
      response = adapters.announcementReceipt(lookupId, tenant).block(Duration.ofSeconds(8));
    } catch (RuntimeException unavailable) {
      response = null;
    }
    return withdrawal ? schedules.settleWithdrawal(operationId, actor, response)
        : schedules.applyReceipt(operationId, actor, response);
  }
}
