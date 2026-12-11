package com.gmweb.service;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.gmweb.model.Mail;
import com.gmweb.repo.MailRepository;
import com.gmweb.security.BackgroundExecutionContext;
import com.gmweb.security.TenantContext;
import org.springframework.data.domain.PageRequest;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import java.time.Duration;
import java.time.Instant;
import java.util.*;

@Service
public class MailScheduler {
  private static final Duration DISPATCH_WINDOW = Duration.ofMinutes(1);
  private final MailRepository mails;
  private final OperationRemoteAdapters adapters;
  private final AuditService audit;
  private final ObjectMapper mapper;
  private final MailDispatchTransitions transitions;

  public MailScheduler(MailRepository mails, OperationRemoteAdapters adapters, AuditService audit, ObjectMapper mapper,
      MailDispatchTransitions transitions) {
    this.mails = mails;
    this.adapters = adapters;
    this.audit = audit;
    this.mapper = mapper;
    this.transitions = transitions;
  }

  @Scheduled(fixedDelayString = "${mail.scheduler.fixed-delay-ms:1000}",
      initialDelayString = "${mail.scheduler.initial-delay-ms:1000}")
  public void dispatchDue() {
    Instant now = Instant.now();
    for (Mail mail : mails.interruptedDispatches(now.minus(DISPATCH_WINDOW), PageRequest.of(0, 100))) {
      try (var context = new BackgroundExecutionContext(mail.getTenantId(), null, null, "scheduler")) {
        transitions.settle(mail, MailDelivery.Outcome.INTERRUPTED);
      }
    }
    for (Long id : mails.findDueIds(now)) {
      if (claim(id)) dispatch(id);
    }
  }

  public boolean claim(Long id) {
    return mails.findById(id).map(mail -> mails.claim(mail.getTenantId(), id, Instant.now()) == 1).orElse(false);
  }

  public void dispatch(Long id) {
    Mail mail = mails.findById(id).orElse(null);
    if (mail == null || !"DISPATCHING".equals(mail.getStatus()) || mail.getDispatchStartedAt() == null) return;
    try (var context = new BackgroundExecutionContext(mail.getTenantId(), null, null, "scheduler")) {
      var outcome = mail.getDispatchStartedAt().isAfter(Instant.now().minus(DISPATCH_WINDOW))
          ? deliver(mail) : MailDelivery.Outcome.INTERRUPTED;
      transitions.settle(mail, outcome);
    }
  }

  private MailDelivery.Outcome deliver(Mail mail) {
    Map<String, Object> body;
    try {
      body = mail.getRequestPayload() == null
          ? Map.of("title", mail.getTitle(), "content", mail.getContent(), "targetScope", mail.getTargetScope())
          : mapper.readValue(mail.getRequestPayload(), new TypeReference<Map<String, Object>>() {});
    } catch (Exception invalidPayload) {
      return MailDelivery.Outcome.PREPARATION_FAILED;
    }
    return MailDelivery.attempt(adapters, body, mail.getIdempotencyKey());
  }

  @Transactional
  public Mail cancel(Long id, String actor) {
    Mail mail = mails.lockForUpdate(TenantContext.require(), id)
        .orElseThrow(() -> new IllegalArgumentException("Mail not found"));
    if (!Set.of("DRAFT", "SCHEDULED").contains(mail.getStatus())) {
      throw new IllegalArgumentException("Mail cannot be cancelled from status " + mail.getStatus());
    }
    mail.setStatus("CANCELLED");
    mail.setNextRetryAt(null);
    Mail saved = mails.saveAndFlush(mail);
    audit.record(actor, "MAIL_CANCELLED", String.valueOf(id), "scheduled mail cancelled");
    return saved;
  }

}
