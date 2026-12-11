package com.gmweb.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.gmweb.model.Mail;
import com.gmweb.model.Tenant;
import com.gmweb.repo.AuditLogRepository;
import com.gmweb.repo.MailRepository;
import com.gmweb.security.TenantContext;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import reactor.core.publisher.Mono;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@SpringBootTest(properties = {
    "spring.datasource.url=jdbc:h2:mem:mail-regression;MODE=MySQL;DB_CLOSE_DELAY=-1",
    "app.worker.scheduling.enabled=false", "app.demo-data.enabled=false"
})
class MailTenantRegressionTest {
  @Autowired MailScheduler scheduler;
  @Autowired MailDispatchTransitions transitions;
  @Autowired MailRepository mails;
  @Autowired AuditLogRepository audits;
  @Autowired com.gmweb.repo.TenantRepository tenants;
  @Autowired PlatformTransactionManager transactions;
  @MockBean OperationRemoteAdapters adapters;
  private Long secondTenant;

  @DynamicPropertySource
  static void database(DynamicPropertyRegistry properties) throws Exception {
    String path = System.getenv("GM_MAIL_CANCEL_TEST_MYSQL");
    if (path == null || path.isBlank()) return;
    var descriptor = new ObjectMapper().readTree(Files.readString(Path.of(path)));
    String password = Files.readString(Path.of(descriptor.path("passwordFile").asText())).trim();
    properties.add("spring.datasource.url", () -> descriptor.path("url").asText());
    properties.add("spring.datasource.username", () -> descriptor.path("username").asText());
    properties.add("spring.datasource.password", () -> password);
  }

  @BeforeEach void fixture() {
    var tenant = new Tenant();
    tenant.setTenantKey("mail-other-" + UUID.randomUUID());
    tenant.setName("Other mail tenant");
    secondTenant = tenants.save(tenant).getId();
  }
  @AfterEach void clearTenant() { TenantContext.clear(); }

  @Test void scheduledMailDispatchesWithItsTenantAndRestoresTheCaller() {
    Mail mail = scheduled(secondTenant, Instant.now().minusSeconds(10));
    when(adapters.mail(anyMap(), anyString())).thenAnswer(call -> {
      assertThat(TenantContext.require()).isEqualTo(secondTenant);
      return Mono.just(Map.of("success", true));
    });
    TenantContext.set(1L);
    scheduler.dispatchDue();
    assertThat(mails.findById(mail.getId()).orElseThrow().getStatus()).isEqualTo("SENT");
    assertThat(TenantContext.require()).isEqualTo(1L);
    assertThat(audits.findByTenantIdOrderByCreatedAtDesc(secondTenant)).hasSize(1)
        .allMatch(audit -> "MAIL_SENT".equals(audit.getAction()));
  }

  @Test void cannotCancelAnotherTenantsMailOrMailAlreadyDispatching() {
    Mail mail = scheduled(secondTenant, Instant.now().plusSeconds(3600));
    TenantContext.set(1L);
    assertThatThrownBy(() -> scheduler.cancel(mail.getId(), "operator")).isInstanceOf(IllegalArgumentException.class);
    assertThat(mails.findById(mail.getId()).orElseThrow().getStatus()).isEqualTo("SCHEDULED");
    mail.setStatus("DISPATCHING");
    mails.save(mail);
    TenantContext.set(secondTenant);
    assertThatThrownBy(() -> scheduler.cancel(mail.getId(), "operator")).isInstanceOf(IllegalArgumentException.class);
  }

  @Test void recoversAnInterruptedClaimAndIgnoresItsLateSettlement() {
    Mail mail = scheduled(secondTenant, Instant.now().minusSeconds(90));
    assertThat(scheduler.claim(mail.getId())).isTrue();
    Mail claimed = mails.findById(mail.getId()).orElseThrow();
    assertThat(claimed.getDispatchStartedAt()).isNotNull();
    claimed.setDispatchStartedAt(Instant.now().minusSeconds(70));
    Mail observed = mails.saveAndFlush(claimed);

    TenantContext.set(1L);
    scheduler.dispatchDue();
    assertThat(TenantContext.require()).isEqualTo(1L);
    TenantContext.set(secondTenant);
    transitions.settle(observed, MailDelivery.Outcome.SENT);
    Mail reviewed = mails.findById(mail.getId()).orElseThrow();
    assertThat(reviewed.getStatus()).isEqualTo("MANUAL_REVIEW");
    assertThat(reviewed.getNextRetryAt()).isNull();
    assertThat(reviewed.getIdempotencyKey()).isEqualTo(mail.getIdempotencyKey());
    assertThat(audits.findByTenantIdOrderByCreatedAtDesc(secondTenant)).extracting("action")
        .containsExactly("MAIL_DISPATCH_UNKNOWN");
    verify(adapters, never()).mail(anyMap(), eq(mail.getIdempotencyKey()));
  }

  @Test void futureMailCannotBeClaimedEarly() {
    Mail mail = scheduled(secondTenant, Instant.now().plusSeconds(3600));
    assertThat(scheduler.claim(mail.getId())).isFalse();
  }

  @Test void cancellationWaitingOnAClaimReturnsTheCurrentStateError() {
    Mail mail = scheduled(secondTenant, Instant.now().minusSeconds(2));
    assertThatThrownBy(() -> afterFirstCommit(() -> assertThat(scheduler.claim(mail.getId())).isTrue(),
        () -> scheduler.cancel(mail.getId(), "operator")))
        .isInstanceOf(ExecutionException.class).hasCauseInstanceOf(IllegalArgumentException.class)
        .hasRootCauseMessage("Mail cannot be cancelled from status DISPATCHING");
    when(adapters.mail(anyMap(), anyString())).thenReturn(Mono.just(Map.of("success", true)));
    scheduler.dispatch(mail.getId());
    verify(adapters).mail(anyMap(), eq(mail.getIdempotencyKey()));
    assertThat(mails.findById(mail.getId()).orElseThrow().getStatus()).isEqualTo("SENT");
    assertThat(audits.findByTenantIdOrderByCreatedAtDesc(secondTenant)).extracting("action").containsExactly("MAIL_SENT");
  }

  @Test void claimWaitingOnCancellationCannotSend() throws Exception {
    Mail mail = scheduled(secondTenant, Instant.now().minusSeconds(2));
    TenantContext.set(secondTenant);
    assertThat(afterFirstCommit(() -> assertThat(scheduler.cancel(mail.getId(), "operator").getStatus())
        .isEqualTo("CANCELLED"), () -> scheduler.claim(mail.getId()))).isFalse();
    scheduler.dispatchDue();
    verifyNoInteractions(adapters);
    assertThat(mails.findById(mail.getId()).orElseThrow().getStatus()).isEqualTo("CANCELLED");
    assertThat(audits.findByTenantIdOrderByCreatedAtDesc(secondTenant)).extracting("action").containsExactly("MAIL_CANCELLED");
  }

  private <T> T afterFirstCommit(Runnable first, Callable<T> competing) throws Exception {
    var thread = Executors.newSingleThreadExecutor();
    try {
      var rival = new TransactionTemplate(transactions).execute(transaction -> {
        first.run();
        var started = new CountDownLatch(1);
        var outcome = thread.submit(() -> {
          TenantContext.set(secondTenant);
          try {
            started.countDown();
            return competing.call();
          } finally {
            TenantContext.clear();
          }
        });
        try {
          assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();
        } catch (InterruptedException interrupted) {
          Thread.currentThread().interrupt();
          throw new AssertionError(interrupted);
        }
        assertThatThrownBy(() -> outcome.get(250, TimeUnit.MILLISECONDS)).isInstanceOf(TimeoutException.class);
        return outcome;
      });
      return rival.get(10, TimeUnit.SECONDS);
    } finally {
      thread.shutdownNow();
    }
  }

  private Mail scheduled(Long tenant, Instant time) {
    Mail mail = new Mail();
    mail.setTenantId(tenant);
    mail.setTitle("Scheduled");
    mail.setContent("Message");
    mail.setTargetScope("ALL");
    mail.setStatus("SCHEDULED");
    mail.setScheduledAt(time);
    mail.setIdempotencyKey(UUID.randomUUID().toString());
    return mails.save(mail);
  }
}
