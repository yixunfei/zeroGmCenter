package com.gmweb.service;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.gmweb.security.TenantContext;
import com.gmweb.service.LegacyExportDownloadLocator.*;
import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.SpyBean;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.transaction.annotation.*;
import org.springframework.transaction.support.*;

@SpringBootTest(properties = {
    "spring.datasource.url=jdbc:h2:mem:legacy-download-read;MODE=MySQL;DB_CLOSE_DELAY=-1",
    "spring.datasource.username=sa", "spring.datasource.password=",
    "spring.jpa.hibernate.ddl-auto=none", "app.data-platform.worker.enabled=false",
    "app.scheduler.enabled=false", "app.scheduler.recovery.enabled=false",
    "app.platform.worker.fixed-delay-ms=3600000", "spring.task.scheduling.enabled=false"
})
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class LegacyExportDownloadReadTest extends LegacyDownloadPreparationFixture {
  @Autowired LegacyExportDownloadReadService downloads;
  @SpyBean LegacyExportDownloadReceiptService receipt;
  @SpyBean AuditService audit;

  @BeforeEach void resetRead() { reset(objectStore, receipt, audit); }
  @AfterEach void resetAfterRead() { reset(objectStore, receipt, audit); }

  byte[] bytes() {
    return ("JSON".equals(job.getFormat()) ? "[{\"action\":\"fixture\"}]"
        : "action\r\nfixture\r\n").getBytes(StandardCharsets.UTF_8);
  }

  LegacyExportDownloadReadService.Content read() {
    return downloads.read(1L, new ById(job.getId()));
  }

  @Test void csvIdAndJsonTokenUseOneReadAndSamePreparationMetadata() {
    for (String format : List.of("CSV", "JSON")) {
      if (format.equals("JSON")) job = artifact(format);
      reset(objectStore, receipt);
      byte[] source = bytes();
      var captured = new AtomicReference<LegacyExportDownloadPreparationService.PreparedDownload>();
      doAnswer(call -> {
        captured.set(call.getArgument(0));
        var result = call.callRealMethod();
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
          @Override public void afterCommit() { steps.add("C-commit"); }
        });
        return result;
      }).when(receipt).record(any());
      when(objectStore.read(job.getObjectKey())).thenAnswer(call -> {
        assertOutsideAfterP();
        return source;
      });
      int before = auditCount();
      var result = downloads.read(1L, format.equals("CSV") ? new ById(job.getId())
          : new ByToken(job.getDownloadToken()));
      assertThat(steps).contains("C-commit");
      assertThat(count()).isEqualTo(8);
      assertThat(auditCount()).isEqualTo(before + 1);
      assertThat(result.copyBytes()).containsExactly(bytes());
      var p = captured.get();
      assertThat(result.jobId()).isEqualTo(p.jobId());
      assertThat(result.format()).isEqualTo(p.format());
      assertThat(result.watermark()).isEqualTo(p.watermark());
      assertThat(result.objectKey()).isEqualTo(p.objectKey());
      assertThat(result.contentType()).isEqualTo(p.contentType());
      assertThat(result.contentLength()).isEqualTo(p.contentLength());
      assertThat(result.contentSha256()).isEqualTo(p.contentSha256());
      source[0] = 0;
      byte[] copy = result.copyBytes(); copy[0] = 1;
      assertThat(result.copyBytes()).containsExactly(bytes());
      assertThat(result.toString()).isEqualTo("DownloadContent[redacted]");
      verify(objectStore).read(job.getObjectKey());
      verifyNoMoreInteractions(objectStore);
      verifyNoInteractions(metrics);
    }
  }

  void assertOutsideAfterP() throws Exception {
    assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
    assertThat(completions).isNotEmpty();
    assertThat(completions.get(completions.size() - 1)).isEqualTo(TransactionSynchronization.STATUS_COMMITTED);
    // Independent physical connection can acquire the same row lock before object I/O returns.
    try (var connection = dedicatedConnection()) {
      connection.setAutoCommit(false);
      try (var statement = connection.createStatement()) { statement.execute("SET LOCK_TIMEOUT 1000"); }
      contender(connection, 1L, job.getId());
      connection.rollback();
    }
  }

  @Test void outerTransactionIsSuspendedAndRestoredIncludingIdentity() {
    var auth = SecurityContextHolder.getContext().getAuthentication();
    var identity = TenantContext.snapshot();
    var template = new TransactionTemplate(transactions);
    template.executeWithoutResult(tx -> {
      var resource = TransactionSynchronizationManager.getResource(dataSource);
      when(objectStore.read(job.getObjectKey())).thenAnswer(call -> {
        assertOutsideAfterP();
        assertThat(TransactionSynchronizationManager.getResource(dataSource)).isNotSameAs(resource);
        return bytes();
      });
      assertThat(read().copyBytes()).containsExactly(bytes());
      assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isTrue();
      assertThat(TransactionSynchronizationManager.getResource(dataSource)).isSameAs(resource);
      assertThat(TenantContext.snapshot()).isEqualTo(identity);
      assertThat(SecurityContextHolder.getContext().getAuthentication()).isSameAs(auth);
      tx.setRollbackOnly();
    });
    assertThat(count()).isEqualTo(8);
    assertThat(auditCount()).isEqualTo(1);
  }

  @Test void revokedAssignmentBeforePPreventsRead() {
    assignments.deleteAll();
    unchanged(() -> assertThatThrownBy(this::read).isInstanceOf(LegacyExportDownloadPolicyException.class));
    verifyNoInteractions(receipt);
  }

  @Test void missingFactsBeforePPreventsRead() {
    jdbc.update("UPDATE export_jobs SET artifact_facts_id=NULL WHERE id=?", job.getId());
    jdbc.update("DELETE FROM legacy_export_artifact_facts WHERE export_job_id=?", job.getId());
    unchanged(() -> assertThatThrownBy(this::read).isInstanceOf(LegacyExportDownloadFactsException.class)
        .extracting("reason").isEqualTo(LegacyExportDownloadFactsException.Reason.DOWNLOAD_FACTS_REQUIRED));
    verifyNoInteractions(receipt);
  }

  @Test void missingObjectAndInfrastructureFailurePropagateOriginalException() {
    for (RuntimeException failure : List.of(new IllegalArgumentException("Object not found"),
        new IllegalStateException("storage unavailable"))) {
      reset(objectStore);
      when(objectStore.read(job.getObjectKey())).thenThrow(failure);
      noSuccessfulEffects(() -> assertThatThrownBy(this::read).isSameAs(failure));
      verifySingleReadWithoutC();
    }
  }

  @Test void lengthDigestAndNullFailuresNeverCallC() {
    byte[] changed = bytes(); changed[0] ^= 1;
    for (byte[] content : new byte[][]{new byte[0], changed, null}) {
      reset(objectStore);
      when(objectStore.read(job.getObjectKey())).thenReturn(content);
      noSuccessfulEffects(() -> assertThatThrownBy(this::read)
          .isExactlyInstanceOf(LegacyExportDownloadFactsException.class)
          .extracting("reason").isEqualTo(LegacyExportDownloadFactsException.Reason.DOWNLOAD_FACTS_INVALID));
      verifySingleReadWithoutC();
    }
  }

  @Test void changedObjectAndFactsBindingsDuringReadRejectWithoutReturn() {
    for (String sql : List.of("UPDATE export_jobs SET object_key='changed' WHERE id=?",
        "UPDATE export_jobs SET artifact_facts_id=NULL WHERE id=?")) {
      jobs.saveAndFlush(job);
      reset(objectStore, receipt);
      var expected = new AtomicReference<List<java.util.Map<String, String>>>();
      when(objectStore.read(job.getObjectKey())).thenAnswer(call -> {
        assertOutsideAfterP(); jdbc.update(sql, job.getId());
        expected.set(snapshot("export_jobs")); return bytes();
      });
      var facts = snapshot("legacy_export_artifact_facts");
      assertThatThrownBy(this::read).isExactlyInstanceOf(LegacyExportDownloadReceiptService.Changed.class);
      assertThat(snapshot("export_jobs")).isEqualTo(expected.get());
      assertThat(snapshot("legacy_export_artifact_facts")).isEqualTo(facts);
      assertThat(auditCount()).isZero();
      verify(receipt).record(any());
      verify(objectStore).read(job.getObjectKey()); verifyNoMoreInteractions(objectStore);
    }
  }

  @Test void expiryDuringReadCommitsOnlyTwoColumnsDespiteOuterRollback() {
    var beforeC = new AtomicReference<List<java.util.Map<String, String>>>();
    when(objectStore.read(job.getObjectKey())).thenAnswer(call -> {
      assertOutsideAfterP();
      jdbc.update("UPDATE export_jobs SET token_expires_at=? WHERE id=?",
          Timestamp.from(Instant.parse("2020-01-01T00:00:00Z")), job.getId());
      beforeC.set(snapshot("export_jobs")); return bytes();
    });
    var facts = snapshot("legacy_export_artifact_facts");
    new TransactionTemplate(transactions).executeWithoutResult(tx -> {
      assertThatThrownBy(this::read).isExactlyInstanceOf(LegacyExportDownloadReceiptService.TokenExpired.class);
      assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isTrue();
      tx.setRollbackOnly();
    });
    var after = snapshot("export_jobs");
    assertThat(after.get(0).remove("status")).isEqualTo("EXPIRED");
    assertThat(after.get(0).remove("updated_at")).isNotEqualTo(beforeC.get().get(0).remove("updated_at"));
    beforeC.get().get(0).remove("status");
    assertThat(after).isEqualTo(beforeC.get());
    assertThat(snapshot("legacy_export_artifact_facts")).isEqualTo(facts);
    assertThat(auditCount()).isZero();
  }

  @Test void revocationAfterPAllowsInFlightButNextRequestRejects() {
    when(objectStore.read(job.getObjectKey())).thenAnswer(call -> {
      assertOutsideAfterP(); assignments.deleteAll(); return bytes();
    });
    assertThat(read().copyBytes()).containsExactly(bytes());
    assertThat(count()).isEqualTo(8); assertThat(auditCount()).isEqualTo(1);
    reset(objectStore, receipt);
    unchanged(() -> assertThatThrownBy(this::read).isInstanceOf(LegacyExportDownloadPolicyException.class));
    verifyNoInteractions(receipt);
  }

  @Test void auditFailureIsWrappedAsInfrastructureAndRollsBackCount() {
    when(objectStore.read(job.getObjectKey())).thenReturn(bytes());
    var failure = new IllegalStateException("audit failed");
    doThrow(failure).when(audit).record(anyString(), anyString(), anyString(), anyString());
    noSuccessfulEffects(() -> assertThatThrownBy(this::read)
        .isExactlyInstanceOf(LegacyExportDownloadInfrastructureException.class)
        .hasCause(failure));
    verify(objectStore).read(job.getObjectKey());
    verify(receipt).record(any());
    assertThat(completions).containsExactly(TransactionSynchronization.STATUS_COMMITTED,
        TransactionSynchronization.STATUS_ROLLED_BACK);
  }

  void verifySingleReadWithoutC() {
    verify(objectStore).read(job.getObjectKey()); verifyNoMoreInteractions(objectStore);
    verifyNoInteractions(receipt, metrics);
  }

  void noSuccessfulEffects(Runnable action) {
    var jobsBefore = snapshot("export_jobs");
    var factsBefore = snapshot("legacy_export_artifact_facts");
    var auditBefore = snapshot("audit_logs");
    var identity = TenantContext.snapshot();
    var auth = SecurityContextHolder.getContext().getAuthentication();
    action.run();
    assertThat(snapshot("export_jobs")).isEqualTo(jobsBefore);
    assertThat(snapshot("legacy_export_artifact_facts")).isEqualTo(factsBefore);
    assertThat(snapshot("audit_logs")).isEqualTo(auditBefore);
    assertThat(TenantContext.snapshot()).isEqualTo(identity);
    assertThat(SecurityContextHolder.getContext().getAuthentication()).isSameAs(auth);
    assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
    verifyNoInteractions(metrics);
  }

  int count() { return jdbc.queryForObject("SELECT download_count FROM export_jobs WHERE id=?", Integer.class, job.getId()); }
  int auditCount() { return jdbc.queryForObject("SELECT COUNT(*) FROM audit_logs WHERE action='EXPORT_DOWNLOADED'", Integer.class); }
}
