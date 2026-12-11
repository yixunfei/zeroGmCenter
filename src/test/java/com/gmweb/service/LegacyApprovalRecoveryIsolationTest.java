package com.gmweb.service;

import static com.gmweb.service.LegacyApprovalCommitHooksTest.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.mockito.AdditionalAnswers.delegatesTo;

import com.gmweb.model.*;
import com.gmweb.repo.*;
import com.gmweb.security.*;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.*;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.dao.TransientDataAccessResourceException;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.util.ReflectionTestUtils;

/** Reuses the real H2/Spring transaction fixture; only observation reads receive injected faults. */
class LegacyApprovalRecoveryIsolationTest {
  enum Fault { NONE, PARENT_READ, DEFINITION_READ, REQUEST_CONSTRUCTION, RECEIVER }
  final LegacyApprovalCommitHooksTest fixture = new LegacyApprovalCommitHooksTest();
  ScheduledJobRun row;
  ScheduledJobRunRepository runBoundary;
  ScheduledJobRepository jobBoundary;
  ScheduledRunProtocol protocol;
  ScheduledJobRecoveryService recovery;
  final AtomicInteger parentReads = new AtomicInteger();
  final AtomicInteger diagnostics = new AtomicInteger();
  final List<TenantContext.Snapshot> observedContexts = new ArrayList<>();
  boolean cleanAuthentication;

  @BeforeAll static void openDatabase() throws Exception { LegacyApprovalCommitHooksTest.setup(); }
  @AfterAll static void closeDatabase() throws Exception { LegacyApprovalCommitHooksTest.close(); }
  @BeforeEach void prepare() {
    fixture.clear();
    var child = fixture.child("SUCCEEDED", "APPROVED");
    row = fixture.run("SUBMITTED", child.getId());
    jdbc.update("UPDATE scheduled_job_runs SET lease_until=? WHERE id=?",
        java.sql.Timestamp.from(Instant.now().minusSeconds(60)), row.getId());
    jdbc.update("UPDATE scheduled_jobs SET game_id=31, environment_id=32, created_by='job-owner' WHERE id=?", row.getJobId());
    runBoundary = mock(ScheduledJobRunRepository.class, delegatesTo(runs));
    jobBoundary = mock(ScheduledJobRepository.class, delegatesTo(jobs));
    protocol = spy(new ScheduledRunProtocol(jobBoundary, runBoundary, null, null, children,
        null, null, null, null, null, null, null, 300, 5));
    context.getAutowireCapableBeanFactory().autowireBean(protocol);
    var diagnostic = new LegacyApprovalHookDiagnostics() {
      @Override public void observeFailed(long tenant) {
        diagnostics.incrementAndGet();
        TenantContext.set(777L); TenantContext.setZone(888L);
        SecurityContextHolder.clearContext();
        throw new IllegalStateException("controlled diagnostic fault");
      }
    };
    ReflectionTestUtils.setField(protocol, "commitHooks", new LegacyApprovalCommitHooks(
        context.getBean(LegacyApprovalHintReceiver.class), diagnostic));
    recovery = new ScheduledJobRecoveryService(jobBoundary, runBoundary, null, protocol, null, "d02", 60, 5, true);
    ReflectionTestUtils.setField(recovery, "sourceDispatcher", context.getBean(LegacyApprovalSourceDispatcher.class));
    ReflectionTestUtils.setField(recovery, "exportJobs", children);
    TenantContext.set(999L);
  }
  @AfterEach void clearContexts() { fixture.contextClean(); }

  void captureObservationContext() {
    observedContexts.add(TenantContext.snapshot());
    cleanAuthentication = SecurityContextHolder.getContext().getAuthentication() == null;
  }

  void inject(Fault fault) {
    doAnswer(call -> {
      if (parentReads.incrementAndGet() == 2) {
        captureObservationContext();
        if (fault == Fault.PARENT_READ) throw new TransientDataAccessResourceException("controlled parent read");
        if (fault == Fault.REQUEST_CONSTRUCTION) {
          var invalid = runs.findByTenantIdAndId(1L, row.getId()).orElseThrow();
          invalid.setRelatedEntityId(0L);
          return Optional.of(invalid);
        }
      }
      return runs.findByTenantIdAndId(1L, row.getId());
    }).when(runBoundary).findByTenantIdAndId(1L, row.getId());
    if (fault == Fault.DEFINITION_READ) doThrow(new TransientDataAccessResourceException("controlled definition read"))
        .when(jobBoundary).findByTenantIdAndId(1L, row.getJobId());
    if (fault == Fault.RECEIVER) {
      // Receiver is still a real NOT_SUPPORTED Spring proxy; its existing test seam throws.
      var failingReceiver = new LegacyApprovalCommitHooksTest.Receiver() {
        @Override @org.springframework.transaction.annotation.Transactional(
            propagation=org.springframework.transaction.annotation.Propagation.NOT_SUPPORTED)
        public void pending(LegacyApprovalPendingObservation request) {
          verifyBoundary(request.tenantId());
          TenantContext.setTrace("receiver-residue");
          throw new IllegalStateException("controlled pending receiver fault");
        }
      };
      var proxy = new org.springframework.aop.framework.ProxyFactory(failingReceiver);
      proxy.addAdvice(new org.springframework.transaction.interceptor.TransactionInterceptor(tx,
          new org.springframework.transaction.annotation.AnnotationTransactionAttributeSource()));
      var diagnostic = new LegacyApprovalHookDiagnostics() {
        @Override public void observeFailed(long tenant) { diagnostics.incrementAndGet(); throw new IllegalStateException("diagnostic fault"); }
      };
      ReflectionTestUtils.setField(protocol, "commitHooks", new LegacyApprovalCommitHooks(
          (LegacyApprovalHintReceiver) proxy.getProxy(), diagnostic));
    }
  }

  @ParameterizedTest @EnumSource(Fault.class)
  void observationFaultCannotBypassRealSettlement(Fault fault) {
    inject(fault);
    var caller = TenantContext.snapshot(); var security = SecurityContextHolder.getContext();
    doAnswer(call -> {
      assertThat(TenantContext.snapshot()).isEqualTo(new TenantContext.Snapshot(1L,31L,32L,null,null,"job-owner"));
      assertThat(SecurityContextHolder.getContext().getAuthentication().getName()).isEqualTo("job-owner");
      return call.callRealMethod();
    }).when(protocol).settleFromChild(1L,row.getId(),"scheduler-recovery");
    assertThat(recovery.recoverRun(1L, row.getId())).isOne();
    verify(protocol, times(1)).settleFromChild(1L,row.getId(),"scheduler-recovery");
    verify(runBoundary, times(1)).completeSuccess(eq(row.getId()),eq(1L),eq(2L),eq(row.getRelatedEntityId()),anyString(),any());
    verify(runBoundary, never()).renew(any(),any(),any(),anyLong(),any(),any());
    var stored = runs.findById(row.getId()).orElseThrow();
    assertThat(stored.getStatus()).isEqualTo("SUCCEEDED");
    assertThat(stored.getFencingToken()).isEqualTo(2L);
    assertThat(stored.getAttemptCount()).isZero();
    assertThat(pending).isEqualTo(fault == Fault.NONE ? 1 : 0);
    assertThat(diagnostics.get()).isEqualTo(fault == Fault.NONE ? 0 : 1);
    assertThat(observedContexts).containsExactly(new TenantContext.Snapshot(1L,null,null,null,null,null));
    assertThat(cleanAuthentication).isTrue();
    assertThat(TenantContext.snapshot()).isEqualTo(caller);
    assertThat(SecurityContextHolder.getContext()).isSameAs(security);
    assertThat(received).isEmpty();
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM scheduled_run_once_events",Integer.class)).isZero();
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM audit_logs",Integer.class)).isZero();
  }

  @Test void settlementFailureStillPropagatesAfterIsolatedReadFailure() {
    inject(Fault.PARENT_READ);
    var failure = new TransientDataAccessResourceException("original settlement fault");
    doThrow(failure).when(runBoundary).completeSuccess(any(),any(),anyLong(),any(),anyString(),any());
    var caller = TenantContext.snapshot(); var security = SecurityContextHolder.getContext();
    assertThatThrownBy(() -> recovery.recoverRun(1L,row.getId())).isSameAs(failure);
    verify(protocol,times(1)).settleFromChild(1L,row.getId(),"scheduler-recovery");
    assertThat(runs.findById(row.getId()).orElseThrow().getStatus()).isEqualTo("SUBMITTED");
    assertThat(diagnostics.get()).isOne();
    assertThat(TenantContext.snapshot()).isEqualTo(caller);
    assertThat(SecurityContextHolder.getContext()).isSameAs(security);
  }

  @Test void unknownRecoveryDoesNotObserveOrSettle() {
    jdbc.update("UPDATE scheduled_job_runs SET status='UNKNOWN' WHERE id=?",row.getId());
    assertThat(recovery.recoverRun(1L,row.getId())).isZero();
    verify(protocol,never()).observeSubmittedRecovery(anyLong(),anyLong());
    verify(protocol,never()).settleFromChild(anyLong(),anyLong(),anyString());
    assertThat(pending).isZero();
    assertThat(runs.findById(row.getId()).orElseThrow().getStatus()).isEqualTo("UNKNOWN");
  }
}
