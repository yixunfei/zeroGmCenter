package com.gmweb.service;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import com.gmweb.model.ExportJob;
import com.gmweb.security.TenantContext;
import java.time.Instant;
import java.util.concurrent.*;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.mock.mockito.SpyBean;
import org.springframework.transaction.support.TransactionTemplate;

abstract class LegacyDownloadReceiptFixture extends LegacyDownloadPreparationFixture {
  @SpyBean LegacyExportDownloadReceiptService receipt;
  @SpyBean AuditService audit;

  @BeforeEach void resetReceipt() { reset(receipt, audit); }

  @Override LegacyExportDownloadPreparationService.PreparedDownload prepare() {
    pConnection = null;
    var result = super.prepare();
    reset(store, reader, policy, subject);
    return result;
  }

  @Test void successUsesCallerArtifactScopeAndRestoresContext() {
    var p = prepare();
    assignments.deleteAll(); // accepted in-flight revocation policy
    TenantContext.setGame(99L); TenantContext.setEnvironment(98L); TenantContext.setTrace("receipt-trace");
    var context = TenantContext.snapshot();
    var auth = org.springframework.security.core.context.SecurityContextHolder.getContext().getAuthentication();
    assertThat(receipt.record(p).downloadCount()).isEqualTo(8);
    assertThat(receipt.record(p).downloadCount()).isEqualTo(9);
    assertThat(TenantContext.snapshot()).isEqualTo(context);
    assertThat(org.springframework.security.core.context.SecurityContextHolder.getContext().getAuthentication()).isSameAs(auth);
    var logs = jdbc.queryForList("SELECT * FROM audit_logs WHERE action='EXPORT_DOWNLOADED'");
    assertThat(logs).hasSize(2);
    var log = logs.get(0);
    assertThat(log.get("operator")).isEqualTo("actual-caller");
    assertThat(((Number)log.get("game_id")).longValue()).isEqualTo(11);
    assertThat(((Number)log.get("environment_id")).longValue()).isEqualTo(22);
    assertThat(log.get("trace_id")).isEqualTo("receipt-trace");
    assertThat(log.get("detail").toString()).contains("original-requester", "SUCCESS", "count=").hasSizeLessThan(2001);
    verifyNoInteractions(objectStore, metrics);
  }

  @Test void changedBindingsAndIdentityRejectWithoutSideEffects() {
    var p = prepare();
    for (String sql : java.util.List.of(
        "UPDATE export_jobs SET status='FAILED' WHERE id=?",
        "UPDATE export_jobs SET object_key='changed' WHERE id=?",
        "UPDATE export_jobs SET artifact_facts_id=NULL WHERE id=?")) {
      jdbc.update(sql, job.getId());
      unchanged(() -> assertThatThrownBy(() -> receipt.record(p)).isInstanceOf(IllegalStateException.class));
      jobs.saveAndFlush(job);
    }
    jdbc.update("UPDATE legacy_export_artifact_facts SET payload_sha256=? WHERE id=?", "0".repeat(64), p.factsId());
    unchanged(() -> assertThatThrownBy(() -> receipt.record(p)).isInstanceOf(LegacyExportDownloadFactsException.class));
    authenticate("other", 1L);
    unchanged(() -> assertThatThrownBy(() -> receipt.record(p)).isInstanceOf(IllegalStateException.class));
  }

  @Test void expiryCommitsOnlyTwoColumnsDespiteOuterRollbackIncludingEquality() {
    for (Instant deadline : new Instant[]{null, Instant.parse("2020-01-01T00:00:00Z"), job.getTokenExpiresAt()}) {
      jobs.saveAndFlush(job);
      var p = prepare();
      jdbc.update("UPDATE export_jobs SET token_expires_at=? WHERE id=?", deadline == null ? null : java.sql.Timestamp.from(deadline), job.getId());
      doReturn(deadline == null ? Instant.now() : deadline).when(receipt).currentTime();
      effects(() -> new TransactionTemplate(transactions).executeWithoutResult(tx -> {
        assertThatThrownBy(() -> receipt.record(p)).isExactlyInstanceOf(LegacyExportDownloadReceiptService.TokenExpired.class);
        tx.setRollbackOnly();
      }), true);
    }
  }

  @Test void auditFailureRollsBackIncrementAndRestoresIdentity() {
    var p = prepare();
    var failure = new IllegalStateException("audit failure");
    doThrow(failure).when(audit).record(anyString(), anyString(), anyString(), anyString());
    unchanged(() -> assertThatThrownBy(() -> receipt.record(p)).isSameAs(failure));
  }

  @Test void concurrentRealTransactionsSerializeWithoutLostCounts() throws Exception {
    var p = prepare();
    // Disable P-only connection observations before exercising concurrent C transactions.
    reset(store, reader);
    var locked = new CountDownLatch(1);
    var release = new CountDownLatch(1);
    var attempted = new CountDownLatch(1);
    var calls = new java.util.concurrent.atomic.AtomicInteger();
    doAnswer(call -> {
      int index = calls.incrementAndGet();
      if (index == 2) attempted.countDown();
      var result = call.callRealMethod();
      if (index == 1) {
        locked.countDown();
        assertThat(release.await(15, TimeUnit.SECONDS)).isTrue();
      }
      return result;
    }).when((com.gmweb.repo.LegacyExportDownloadPreparationStore) org.springframework.test.util.AopTestUtils.getUltimateTargetObject(store)).lockCurrent(anyLong(), any());
    var pool = Executors.newFixedThreadPool(2);
    Callable<Integer> task = () -> {
      try (var context = new com.gmweb.security.BackgroundExecutionContext(1L, null, null, "actual-caller")) {
        return receipt.record(p).downloadCount();
      }
    };
    try {
      var first = pool.submit(task);
      assertThat(locked.await(10, TimeUnit.SECONDS)).isTrue();
      var second = pool.submit(task);
      assertThat(attempted.await(10, TimeUnit.SECONDS)).isTrue();
      assertThat(second.isDone()).isFalse();
      release.countDown();
      assertThat(java.util.List.of(first.get(20, TimeUnit.SECONDS), second.get(20, TimeUnit.SECONDS))).containsExactly(8,9);
      assertThat(jdbc.queryForObject("SELECT download_count FROM export_jobs WHERE id=?", Integer.class, job.getId())).isEqualTo(9);
      assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM audit_logs WHERE action='EXPORT_DOWNLOADED'", Integer.class)).isEqualTo(2);
    } finally {
      release.countDown(); pool.shutdownNow(); assertThat(pool.awaitTermination(25, TimeUnit.SECONDS)).isTrue();
    }
    verifyNoInteractions(objectStore, metrics);
  }
}


