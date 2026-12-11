package com.gmweb.service;

import com.gmweb.model.Mail;
import com.gmweb.notification.NotificationService;
import com.gmweb.repo.MailRepository;
import com.gmweb.security.TenantContext;
import org.junit.jupiter.api.*;
import java.time.Instant;
import java.time.Duration;
import java.util.Optional;
import reactor.core.publisher.Mono;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class MailSchedulerTest {
  private final MailRepository mails = mock(MailRepository.class);
  private final OperationRemoteAdapters adapters = mock(OperationRemoteAdapters.class);
  private final AuditService audit = mock(AuditService.class);
  private final NotificationService notifications = mock(NotificationService.class);
  private final MailDispatchTransitions transitions = new MailDispatchTransitions(mails, audit, notifications, 2, 60);
  private final MailScheduler scheduler = new MailScheduler(mails, adapters, audit,
      new com.fasterxml.jackson.databind.ObjectMapper(), transitions);

  @BeforeEach void tenant() { TenantContext.set(1L); }
  @AfterEach void clearTenant() { TenantContext.clear(); }

  @Test void claimIsAtomic() {
    when(mails.findById(7L)).thenReturn(Optional.of(mail(7L, "SCHEDULED")));
    when(mails.claim(eq(1L), eq(7L), any(Instant.class))).thenReturn(1).thenReturn(0);
    assertThat(scheduler.claim(7L)).isTrue();
    assertThat(scheduler.claim(7L)).isFalse();
  }

  @Test void cancelClearsRetry() {
    Mail mail = mail(8L, "SCHEDULED");
    mail.setNextRetryAt(Instant.now());
    when(mails.lockForUpdate(1L, 8L)).thenReturn(Optional.of(mail));
    when(mails.saveAndFlush(any())).thenAnswer(call -> call.getArgument(0));
    Mail result = scheduler.cancel(8L, "operator");
    assertThat(result.getStatus()).isEqualTo("CANCELLED");
    assertThat(result.getNextRetryAt()).isNull();
  }

  @Test void preparationFailureRetriesThenFailsAndNotifies() {
    Mail mail = mail(9L, "DISPATCHING");
    when(mails.lockForUpdate(1L, 9L)).thenReturn(Optional.of(mail));
    transitions.settle(mail, MailDelivery.Outcome.PREPARATION_FAILED);
    assertThat(mail.getStatus()).isEqualTo("SCHEDULED");
    assertThat(mail.getNextRetryAt()).isAfter(Instant.now());
    mail.setStatus("DISPATCHING");
    mail.setRetryCount(2);
    transitions.settle(mail, MailDelivery.Outcome.PREPARATION_FAILED);
    assertThat(mail.getStatus()).isEqualTo("FAILED");
    verify(notifications).notify(any());
  }

  @Test void indeterminateResponseDisarmsRetriesAndKeepsTheStableKey() {
    Mail mail = mail(10L, "DISPATCHING");
    mail.setDispatchStartedAt(Instant.now().minus(Duration.ofSeconds(2)));
    when(mails.findById(10L)).thenReturn(Optional.of(mail));
    when(mails.lockForUpdate(1L, 10L)).thenReturn(Optional.of(mail));
    when(adapters.mail(anyMap(), eq("k10"))).thenReturn(Mono.empty());

    scheduler.dispatch(10L);
    scheduler.dispatch(10L);
    assertThat(mail.getStatus()).isEqualTo("MANUAL_REVIEW");
    assertThat(mail.getNextRetryAt()).isNull();
    assertThat(mail.getRetryCount()).isZero();
    assertThat(mail.getIdempotencyKey()).isEqualTo("k10");
    verify(adapters).mail(anyMap(), eq("k10"));
    verify(audit).record(eq("scheduler"), eq("MAIL_DISPATCH_UNKNOWN"), eq("10"), anyString());
    verifyNoInteractions(notifications);
  }

  private Mail mail(Long id, String status) {
    Mail mail = new Mail();
    mail.setId(id);
    mail.setTenantId(1L);
    mail.setStatus(status);
    mail.setTitle("t");
    mail.setContent("c");
    mail.setTargetScope("ALL");
    mail.setIdempotencyKey("k" + id);
    return mail;
  }
}
