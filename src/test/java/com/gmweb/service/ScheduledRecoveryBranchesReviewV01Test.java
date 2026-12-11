package com.gmweb.service;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.gmweb.model.ScheduledJob;
import com.gmweb.model.ScheduledJobRun;
import com.gmweb.repo.*;
import java.time.Duration;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.test.util.ReflectionTestUtils;

class ScheduledRecoveryBranchesReviewV01Test {
  private final ScheduledJobRepository jobs = mock(ScheduledJobRepository.class);
  private final ScheduledJobRunRepository runs = mock(ScheduledJobRunRepository.class);
  private final ScheduledJobClaimRepository claims = mock(ScheduledJobClaimRepository.class);
  private final ScheduledRunProtocol protocol = mock(ScheduledRunProtocol.class);
  private final QueryEngineService queries = mock(QueryEngineService.class);

  private ScheduledJobRecoveryService fixture() {
    ScheduledJob j = new ScheduledJob();
    j.setId(7L); j.setTenantId(1L); j.setTaskType("COMMAND"); j.setCreatedBy("reviewer");
    ScheduledJobRun r = new ScheduledJobRun();
    r.setId(42L); r.setTenantId(1L); r.setJobId(7L); r.setStatus(ScheduledJobRun.SUBMITTING);
    r.setFencingToken(3L); r.setOwnerId("review-owner"); r.setIdempotencyKey("review-key");
    r.setCancelRequested("review cancel intent"); r.setAttemptCount(4);
    when(protocol.lease()).thenReturn(Duration.ofSeconds(300));
    when(runs.reclaim(eq(42L), eq(1L), anyString(), any(), any(), anySet())).thenReturn(1);
    when(runs.findByTenantIdAndId(1L, 42L)).thenReturn(Optional.of(r));
    when(jobs.findById(7L)).thenReturn(Optional.of(j));
    when(runs.renew(eq(42L), eq(1L), anyString(), eq(3L), any(), anySet())).thenReturn(1);
    when(runs.markUnknownFromSubmitting(eq(42L), eq(1L), eq(3L), any())).thenReturn(1);
    var recovery = new ScheduledJobRecoveryService(jobs, runs, claims, protocol, queries, "review", 60, 5, true);
    ReflectionTestUtils.setField(recovery, "parentWriter", new LegacyApprovalParentWriteService(
        runs, jobs, mock(LegacyApprovalObservationStore.class), mock(LegacyApprovalCommitHooks.class)));
    return recovery;
  }

  @Test void initialProbeFailureMustEnterP5() {
    ScheduledJobRecoveryService recovery = fixture();
    when(protocol.probeChild(any(), anyString()))
        .thenThrow(new DataAccessResourceFailureException("controlled probe failure"));
    assertThatCode(() -> recovery.recoverRun(1L, 42L)).doesNotThrowAnyException();
    verify(runs).markUnknownFromSubmitting(eq(42L), eq(1L), eq(3L), any());
  }

  @Test void conflictReprobeFailureMustEnterP5() {
    ScheduledJobRecoveryService recovery = fixture();
    when(protocol.probeChild(any(), anyString())).thenReturn(Optional.empty())
        .thenThrow(new DataAccessResourceFailureException("controlled reprobe failure"));
    when(protocol.submitChild(any(), anyLong()))
        .thenThrow(new DataIntegrityViolationException("controlled unique conflict"));
    assertThatCode(() -> recovery.recoverRun(1L, 42L)).doesNotThrowAnyException();
    verify(runs).markUnknownFromSubmitting(eq(42L), eq(1L), eq(3L), any());
  }

  @Test void inconclusiveAuditMustRetainCancelIntent() {
    ScheduledJobRecoveryService recovery = fixture();
    when(protocol.probeChild(any(), anyString())).thenReturn(Optional.empty());
    when(protocol.submitChild(any(), anyLong())).thenThrow(new RuntimeException("controlled temporary failure"));
    recovery.recoverRun(1L, 42L);
    verify(protocol).audit(eq(1L), eq("SCHED_RECOVERY_INCONCLUSIVE"), eq(42L), contains("review cancel intent"));
  }

  @Test void differentExportParametersMustHaveDifferentFingerprints() {
    String a = ExportJobService.requestFingerprint("q", Map.of("x", "a, y=b"), "CSV", "actor");
    String b = ExportJobService.requestFingerprint("q", Map.of("x", "a", "y", "b"), "CSV", "actor");
    assertThat(a).as("different maps must not reuse the same request_key fingerprint").isNotEqualTo(b);
  }
}
