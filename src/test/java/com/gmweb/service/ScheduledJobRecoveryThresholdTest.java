package com.gmweb.service;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.gmweb.model.ScheduledJob;
import com.gmweb.model.ScheduledJobRun;
import com.gmweb.repo.ScheduledJobClaimRepository;
import com.gmweb.repo.ScheduledJobRepository;
import com.gmweb.repo.ScheduledJobRunRepository;
import com.gmweb.repo.LegacyApprovalObservationStore;
import java.time.Instant;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * P5/T9R threshold flow: repeated temporary failures keep SUBMITTING (lease renewed, intent
 * preserved), and only at the approved threshold does the cancel-aware T9R safe terminal fire with
 * its audit and manual-entry notification.
 */
class ScheduledJobRecoveryThresholdTest {
  private final ScheduledJobRepository jobs = mock(ScheduledJobRepository.class);
  private final ScheduledJobRunRepository runs = mock(ScheduledJobRunRepository.class);
  private final ScheduledJobClaimRepository claims = mock(ScheduledJobClaimRepository.class);
  private final ScheduledRunProtocol protocol = mock(ScheduledRunProtocol.class);
  private final QueryEngineService queries = mock(QueryEngineService.class);

  private ScheduledJobRecoveryService recovery(int maxUncertain) {
    var recovery = new ScheduledJobRecoveryService(
        jobs, runs, claims, protocol, queries, "test-instance", 60L, maxUncertain, true);
    org.springframework.test.util.ReflectionTestUtils.setField(recovery, "parentWriter",
        new LegacyApprovalParentWriteService(runs, jobs, mock(LegacyApprovalObservationStore.class),
            mock(LegacyApprovalCommitHooks.class)));
    return recovery;
  }

  private ScheduledJobRun submittingRun(int attemptCount) {
    ScheduledJobRun run = new ScheduledJobRun();
    run.setId(42L);
    run.setTenantId(1L);
    run.setJobId(7L);
    run.setIdempotencyKey("h08-threshold");
    run.setStatus(ScheduledJobRun.SUBMITTING);
    run.setFencingToken(3L);
    run.setOwnerId("recovery:test-instance:1");
    run.setAttemptCount(attemptCount);
    run.setLeaseUntil(Instant.now().minusSeconds(5));
    return run;
  }

  private ScheduledJob commandJob() {
    ScheduledJob job = new ScheduledJob();
    job.setId(7L);
    job.setTenantId(1L);
    job.setTaskType("COMMAND");
    job.setTargetRef("cmd.key");
    job.setJobKey("h08-threshold");
    job.setName("threshold");
    return job;
  }

  private void stubReclaim(ScheduledJobRun run) {
    when(runs.reclaim(eq(run.getId()), eq(1L), anyString(), any(), any(),
            eq(ScheduledJobRun.TERMINAL)))
        .thenReturn(1);
    when(runs.findByTenantIdAndId(1L, run.getId())).thenReturn(Optional.of(run));
    when(jobs.findById(run.getJobId())).thenReturn(Optional.of(commandJob()));
    when(protocol.lease()).thenReturn(java.time.Duration.ofSeconds(300));
    when(protocol.probeChild(any(), anyString())).thenReturn(Optional.empty());
    org.mockito.Mockito.doThrow(new RuntimeException("timeout"))
        .when(protocol)
        .submitChild(any(), anyLong());
  }

  @Test
  void temporaryFailureBelowThresholdOnlyRenewsTheLease() {
    ScheduledJobRun run = submittingRun(1);
    stubReclaim(run);
    when(runs.renew(eq(run.getId()), eq(1L), anyString(), eq(3L), any(),
            eq(ScheduledJobRun.TERMINAL)))
        .thenReturn(1);

    recovery(5).recoverRun(1L, run.getId());

    // P5: no FAILED, no UNKNOWN; SUBMITTING is kept with the lease renewed and uncertainty audited.
    verify(runs).renew(eq(run.getId()), eq(1L), anyString(), eq(3L), any(),
        eq(ScheduledJobRun.TERMINAL));
    verify(protocol).audit(eq(1L), eq("SCHED_SUBMIT_UNCERTAIN"), eq(run.getId()), anyString());
    verify(runs, never()).markUnknownFromSubmitting(anyLong(), anyLong(), anyLong(), any());
    verify(protocol, never()).settleRejected(anyLong(), anyLong(), anyLong(), anyString(), anyString());
    verify(protocol, never()).notifyEvent(anyString(), any(), anyString());
  }

  @Test
  void reachingTheThresholdFiresTheCancelAwareT9RSafeTerminal() {
    ScheduledJobRun run = submittingRun(4); // 4 + this renew reaches the threshold of 5
    stubReclaim(run);
    when(runs.renew(eq(run.getId()), eq(1L), anyString(), eq(3L), any(),
            eq(ScheduledJobRun.TERMINAL)))
        .thenReturn(1);
    when(runs.markUnknownFromSubmitting(eq(run.getId()), eq(1L), eq(3L), any())).thenReturn(1);

    recovery(5).recoverRun(1L, run.getId());

    verify(runs).markUnknownFromSubmitting(eq(run.getId()), eq(1L), eq(3L), any());
    verify(protocol).audit(eq(1L), eq("SCHED_RECOVERY_INCONCLUSIVE"), eq(run.getId()), anyString());
    verify(protocol).notifyEvent(eq("SCHED_RECOVERY_INCONCLUSIVE"), any(), anyString());
    // T9R is a safe-terminal exception, never a substitute for SETTLE-OK/FAIL.
    verify(runs, never()).settleOk(anyLong(), anyLong(), anyLong(), anyString(), anyLong());
    verify(runs, never()).settleFail(anyLong(), anyLong(), anyLong(), anyString(), any());
  }
}
