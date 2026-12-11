package com.gmweb.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anySet;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.gmweb.model.ScheduledJob;
import com.gmweb.model.ScheduledJobRun;
import com.gmweb.repo.ScheduledJobClaimRepository;
import com.gmweb.repo.ScheduledJobRepository;
import com.gmweb.repo.ScheduledJobRunRepository;
import com.gmweb.web.OperationConflictException;
import java.time.Duration;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

/**
 * R4 §9.5/N26: the SCHED_RECOVERY_REJECT audit must carry the safe rejection classification of
 * the actual business exception, so different rejection kinds produce distinguishable details.
 * Nothing but the exception class name may reach the audit (no raw messages).
 */
class ScheduledRecoveryRejectClassificationTest {
  private final ScheduledJobRepository jobs = mock(ScheduledJobRepository.class);
  private final ScheduledJobRunRepository runs = mock(ScheduledJobRunRepository.class);
  private final ScheduledJobClaimRepository claims = mock(ScheduledJobClaimRepository.class);
  private final ScheduledRunProtocol protocol = mock(ScheduledRunProtocol.class);
  private final QueryEngineService queries = mock(QueryEngineService.class);

  @BeforeEach
  void stubHappyReclaim() {
    ScheduledJob j = new ScheduledJob();
    j.setId(7L);
    j.setTenantId(1L);
    j.setTaskType("COMMAND");
    j.setCreatedBy("reviewer");
    ScheduledJobRun r = new ScheduledJobRun();
    r.setId(42L);
    r.setTenantId(1L);
    r.setJobId(7L);
    r.setStatus(ScheduledJobRun.SUBMITTING);
    r.setFencingToken(3L);
    r.setOwnerId("review-owner");
    r.setIdempotencyKey("review-key");
    when(protocol.lease()).thenReturn(Duration.ofSeconds(300));
    when(runs.reclaim(eq(42L), eq(1L), anyString(), any(), any(), anySet())).thenReturn(1);
    when(runs.findByTenantIdAndId(1L, 42L)).thenReturn(Optional.of(r));
    when(jobs.findById(7L)).thenReturn(Optional.of(j));
  }

  private ArgumentCaptor<String> rejectedWith(RuntimeException rejection) {
    when(protocol.probeChild(any(), anyString())).thenThrow(rejection);
    when(protocol.settleRejected(anyLong(), anyLong(), anyLong(), anyString(), anyString()))
        .thenReturn(1);
    new ScheduledJobRecoveryService(jobs, runs, claims, protocol, queries, "review", 60, 5, true)
        .recoverRun(1L, 42L);
    ArgumentCaptor<String> detail = ArgumentCaptor.forClass(String.class);
    verify(protocol).audit(eq(1L), eq("SCHED_RECOVERY_REJECT"), eq(42L), detail.capture());
    return detail;
  }

  @Test
  void validationRejectionIsClassifiedByItsExceptionType() {
    ArgumentCaptor<String> detail =
        rejectedWith(new IllegalArgumentException("controlled validation refusal"));
    assertThat(detail.getValue()).contains("class=IllegalArgumentException");
    assertThat(detail.getValue()).doesNotContain("controlled validation refusal");
  }

  @Test
  void conflictRejectionIsClassifiedByItsExceptionType() {
    ArgumentCaptor<String> detail =
        rejectedWith(new OperationConflictException("controlled conflict refusal"));
    assertThat(detail.getValue()).contains("class=OperationConflictException");
    assertThat(detail.getValue()).doesNotContain("controlled conflict refusal");
  }

  @Test
  void differentRejectionClassesProduceDistinguishableAudits() {
    when(protocol.probeChild(any(), anyString()))
        .thenThrow(new IllegalArgumentException("controlled validation refusal"))
        .thenThrow(new OperationConflictException("controlled conflict refusal"));
    when(protocol.settleRejected(anyLong(), anyLong(), anyLong(), anyString(), anyString()))
        .thenReturn(1);
    ScheduledJobRecoveryService recoveryService =
        new ScheduledJobRecoveryService(jobs, runs, claims, protocol, queries, "review", 60, 5, true);
    recoveryService.recoverRun(1L, 42L);
    recoveryService.recoverRun(1L, 42L);
    ArgumentCaptor<String> detail = ArgumentCaptor.forClass(String.class);
    verify(protocol, times(2)).audit(eq(1L), eq("SCHED_RECOVERY_REJECT"), eq(42L), detail.capture());
    assertThat(detail.getAllValues().get(0)).contains("class=IllegalArgumentException");
    assertThat(detail.getAllValues().get(1)).contains("class=OperationConflictException");
    assertThat(detail.getAllValues().get(0)).isNotEqualTo(detail.getAllValues().get(1));
  }
}
