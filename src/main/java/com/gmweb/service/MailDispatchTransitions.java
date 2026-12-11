package com.gmweb.service;

import com.gmweb.model.Mail;
import com.gmweb.notification.NotificationMessage;
import com.gmweb.notification.NotificationService;
import com.gmweb.repo.MailRepository;
import com.gmweb.security.TenantContext;
import java.time.Instant;
import java.util.Map;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
class MailDispatchTransitions {
  private final MailRepository mails;
  private final AuditService audit;
  private final NotificationService notifications;
  private final int maxRetries;
  private final long baseDelay;

  MailDispatchTransitions(MailRepository mails, AuditService audit, NotificationService notifications,
      @Value("${mail.scheduler.max-retries:3}") int maxRetries,
      @Value("${mail.scheduler.base-delay-seconds:60}") long baseDelay) {
    this.mails = mails;
    this.audit = audit;
    this.notifications = notifications;
    this.maxRetries = maxRetries;
    this.baseDelay = baseDelay;
  }

  @Transactional
  public void settle(Mail claimed, MailDelivery.Outcome outcome) {
    mails.lockForUpdate(TenantContext.require(), claimed.getId())
        .filter(current -> "DISPATCHING".equals(current.getStatus()) && current.getVersion() == claimed.getVersion())
        .ifPresent(current -> complete(current, outcome));
  }

  private void complete(Mail mail, MailDelivery.Outcome outcome) {
    mail.setStatus(outcome.status);
    mail.setErrorSummary(outcome.note);
    mail.setNextRetryAt(null);
    mail.setDispatchStartedAt(null);
    if (outcome == MailDelivery.Outcome.PREPARATION_FAILED) {
      int attempt = mail.getRetryCount() + 1;
      mail.setRetryCount(attempt);
      if (attempt <= maxRetries) {
        mail.setStatus("SCHEDULED");
        mail.setNextRetryAt(Instant.now().plusSeconds(baseDelay * (1L << Math.min(attempt - 1, 20))));
      }
    }
    long id = mail.getId();
    String action = switch (mail.getStatus()) {
      case "SENT" -> "MAIL_SENT";
      case "MANUAL_REVIEW" -> "MAIL_DISPATCH_UNKNOWN";
      default -> "MAIL_DISPATCH_FAILED";
    };
    audit.record("scheduler", action, Long.toString(id), outcome.note == null ? "mail dispatched" : outcome.note);
    if ("FAILED".equals(mail.getStatus())) {
      notifications.notify(new NotificationMessage("MAIL_DISPATCH_FINAL_FAILED", "mail:" + id,
          "Mail dispatch failed", outcome.note, Map.of("mailId", id, "attempt", Math.max(1, mail.getRetryCount()))));
    }
  }
}
