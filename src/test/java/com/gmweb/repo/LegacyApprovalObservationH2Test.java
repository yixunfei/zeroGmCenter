package com.gmweb.repo;

import static com.gmweb.service.LegacyApprovalHint.Kind.*;
import static com.gmweb.service.LegacyApprovalHint.Outcome.*;
import static com.gmweb.service.LegacyApprovalObservationResult.Skip.*;
import static org.assertj.core.api.Assertions.*;

import com.gmweb.security.TenantContext;
import com.gmweb.service.*;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.*;
import org.springframework.aop.support.AopUtils;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.*;

class LegacyApprovalObservationH2Test {
  LegacyApprovalObservationFixture f;
  @BeforeEach void setup() {
    var ds = new DriverManagerDataSource("jdbc:h2:mem:observe" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1", "sa", "");
    f = new LegacyApprovalObservationFixture(ds, false);
  }
  @AfterEach void close() { f.close(); }
  LegacyApprovalObservation value(LegacyApprovalObservationResult r) {
    assertThat(r.skip()).isNull(); assertThat(r.observation()).isNotNull(); return r.observation();
  }
  void skipped(LegacyApprovalObservationResult r, LegacyApprovalObservationResult.Skip reason) {
    assertThat(r.skip()).isEqualTo(reason); assertThat(r.observation()).isNull(); assertThat(r.definitionContext()).isNull();
  }

  @Test void allSixEventsRetainHistoricalAndCurrentAxes() {
    assertThat(AopUtils.isAopProxy(f.observer)).isTrue();
    var pending = f.parent(APPROVAL_PENDING, SUBMITTED, 20L);
    Instant before = Instant.now();
    var result = f.observer.observe(pending);
    var p = value(result);
    assertThat(p.committedOutcome()).isEqualTo(SUBMITTED);
    assertThat(p.source()).isEqualTo(LegacyApprovalObservation.Source.COMMITTED_HINT);
    assertThat(p.parentStatus()).isEqualTo(LegacyApprovalEvent.Parent.SUBMITTED);
    assertThat(p.childStatus()).isEqualTo(LegacyApprovalEvent.Child.PENDING_APPROVAL);
    assertThat(p.approvalState()).isEqualTo(LegacyApprovalEvent.Approval.PENDING);
    assertThat(p.observedAt()).isBetween(before, Instant.now());
    assertThat(p.manualRequired()).isFalse(); assertThat(p.readEntry()).isEqualTo("/api/legacy-export-approvals/items/20");
    assertThat(result.definitionContext()).isEqualTo(new LegacyApprovalObservationResult.DefinitionContext(71L, 72L));
    var recovery = value(f.observer.observe(new LegacyApprovalPendingObservation(41, 30, 10, 20)));
    assertThat(recovery.committedOutcome()).isNull();
    assertThat(recovery.source()).isEqualTo(LegacyApprovalObservation.Source.RECOVERY_CURRENT);

    f.childState("RUNNING", "APPROVED");
    var approved = value(f.observer.observe(f.child(APPROVAL_DECIDED, APPROVED)));
    assertThat(approved.committedOutcome()).isEqualTo(APPROVED);
    assertThat(approved.childStatus()).isEqualTo(LegacyApprovalEvent.Child.RUNNING);
    assertThat(approved.readEntry(LegacyApprovalEvent.Entry.RUN_APPROVAL))
        .isEqualTo("/api/scheduled-jobs/10/runs/30/export-approval");
    assertThatThrownBy(() -> approved.readEntry(LegacyApprovalEvent.Entry.HISTORY)).isInstanceOf(IllegalArgumentException.class);
    f.childState("SUCCEEDED", "APPROVED");
    assertThat(value(f.observer.observe(f.child(APPROVAL_DECIDED, APPROVED))).childStatus()).isEqualTo(LegacyApprovalEvent.Child.SUCCEEDED);
    f.childState("REJECTED", "REJECTED");
    assertThat(value(f.observer.observe(f.child(APPROVAL_DECIDED, REJECTED))).approvalState()).isEqualTo(LegacyApprovalEvent.Approval.REJECTED);
    f.childState("REJECTED", "EXPIRED");
    assertThat(value(f.observer.observe(f.child(APPROVAL_EXPIRED, EXPIRED))).approvalState()).isEqualTo(LegacyApprovalEvent.Approval.EXPIRED);

    f.parentState("UNKNOWN");
    var unknown = value(f.observer.observe(f.parent(PARENT_UNKNOWN, UNKNOWN, 20L)));
    assertThat(unknown.manualRequired()).isTrue();
    assertThat(unknown.readEntry()).isEqualTo("/api/scheduled-jobs/10/runs/30/export-approval");
    var late = value(f.observer.observe(f.child(LATE_CHILD_TERMINAL, EXPIRED)));
    assertThat(late.committedOutcome()).isEqualTo(EXPIRED);
    assertThat(late.childStatus()).isEqualTo(LegacyApprovalEvent.Child.REJECTED);
    assertThat(late.approvalState()).isEqualTo(LegacyApprovalEvent.Approval.EXPIRED);
    f.childState("REJECTED", "REJECTED");
    assertThat(value(f.observer.observe(f.child(APPROVAL_DECIDED, REJECTED))).manualRequired()).isTrue();
    assertThat(value(f.observer.observe(f.child(LATE_CHILD_TERMINAL, REJECTED))).manualRequired()).isTrue();
    f.childState("FAILED", "APPROVED");
    assertThat(value(f.observer.observe(f.child(LATE_CHILD_TERMINAL, FAILED))).childStatus()).isEqualTo(LegacyApprovalEvent.Child.FAILED);
    f.childState("SUCCEEDED", "APPROVED");
    var afterRetry = value(f.observer.observe(f.child(LATE_CHILD_TERMINAL, FAILED)));
    assertThat(afterRetry.committedOutcome()).isEqualTo(FAILED);
    assertThat(afterRetry.childStatus()).isEqualTo(LegacyApprovalEvent.Child.SUCCEEDED);

    f.parentState("SUCCEEDED");
    assertThat(value(f.observer.observe(f.parent(MANUAL_RESOLVED, SUCCEEDED, 20L))).manualRequired()).isFalse();
    f.parentState("FAILED"); f.childState("REJECTED", "EXPIRED");
    assertThat(value(f.observer.observe(f.parent(MANUAL_RESOLVED, FAILED, 20L))).childStatus()).isEqualTo(LegacyApprovalEvent.Child.REJECTED);
    f.parentState("UNKNOWN"); f.jdbc.update("UPDATE scheduled_job_runs SET related_entity_type=NULL,related_entity_id=NULL WHERE id=30");
    var unlinked = value(f.observer.observe(f.parent(PARENT_UNKNOWN, UNKNOWN, null)));
    assertThat(unlinked.exportId()).isNull(); assertThat(unlinked.childStatus()).isEqualTo(LegacyApprovalEvent.Child.UNAVAILABLE);
    assertThat(unlinked.approvalState()).isEqualTo(LegacyApprovalEvent.Approval.UNAVAILABLE);
    assertThat(unlinked.readEntry()).isEqualTo("/api/scheduled-jobs/10/runs");
    assertThatThrownBy(() -> unlinked.readEntry(LegacyApprovalEvent.Entry.ITEM)).isInstanceOf(IllegalArgumentException.class);
  }

  @Test void staleFactsDoNotCreateEvents() {
    var pending = f.parent(APPROVAL_PENDING, SUBMITTED, 20L);
    skipped(f.observer.observe(f.child(APPROVAL_EXPIRED, EXPIRED)), PRECONDITION_NOT_MET);
    f.jdbc.update("UPDATE scheduled_job_runs SET cancel_requested='intent' WHERE id=30");
    skipped(f.observer.observe(pending), PRECONDITION_NOT_MET);
    skipped(f.observer.observe(new LegacyApprovalPendingObservation(41, 30, 10, 20)), PRECONDITION_NOT_MET);
    f.jdbc.update("UPDATE scheduled_job_runs SET cancel_requested=NULL WHERE id=30");
    f.childState("RUNNING", "APPROVED");
    skipped(f.observer.observe(pending), PRECONDITION_NOT_MET);
    skipped(f.observer.observe(f.child(APPROVAL_EXPIRED, EXPIRED)), PRECONDITION_NOT_MET);
    skipped(f.observer.observe(f.child(APPROVAL_DECIDED, REJECTED)), PRECONDITION_NOT_MET);
    f.childState("PENDING", "NOT_REQUIRED");
    skipped(f.observer.observe(f.child(APPROVAL_DECIDED, APPROVED)), PRECONDITION_NOT_MET);
    f.childState("RUNNING", "APPROVED");
    f.parentState("UNKNOWN");
    skipped(f.observer.observe(pending), PRECONDITION_NOT_MET);
    skipped(f.observer.observe(f.child(LATE_CHILD_TERMINAL, FAILED)), PRECONDITION_NOT_MET);
    f.parentState("CANCELLING"); f.childState("FAILED", "APPROVED");
    skipped(f.observer.observe(f.parent(PARENT_UNKNOWN, UNKNOWN, 20L)), PRECONDITION_NOT_MET);
    skipped(f.observer.observe(f.child(LATE_CHILD_TERMINAL, FAILED)), PRECONDITION_NOT_MET);
    f.parentState("SUCCEEDED");
    skipped(f.observer.observe(f.parent(MANUAL_RESOLVED, SUCCEEDED, 20L)), PRECONDITION_NOT_MET);
    skipped(f.observer.observe(f.parent(PARENT_UNKNOWN, UNKNOWN, 20L)), PRECONDITION_NOT_MET);
    skipped(f.observer.observe(f.child(LATE_CHILD_TERMINAL, FAILED)), PRECONDITION_NOT_MET);
    f.parentState("SUBMITTED"); f.childState("REJECTED", "REJECTED");
    skipped(f.observer.observe(pending), PRECONDITION_NOT_MET);
    skipped(f.observer.observe(f.child(LATE_CHILD_TERMINAL, REJECTED)), PRECONDITION_NOT_MET);
  }

  @Test void tenantAnchorsUniquenessTypeAndMetadataFailClosed() {
    var pending = f.parent(APPROVAL_PENDING, SUBMITTED, 20L);
    f.jdbc.update("INSERT INTO scheduled_job_runs VALUES(31,41,10,'SUBMITTED','EXPORT',20,NULL,0,0)");
    skipped(f.observer.observe(pending), ANCHOR_INVALID);
    skipped(f.observer.observe(f.child(APPROVAL_DECIDED, APPROVED)), ANCHOR_INVALID);
    f.jdbc.update("DELETE FROM scheduled_job_runs WHERE id=31");
    f.jdbc.update("INSERT INTO scheduled_job_runs VALUES(31,42,10,'SUBMITTED','EXPORT',20,NULL,0,0)");
    value(f.observer.observe(pending));
    skipped(f.observer.observe(new LegacyApprovalPendingObservation(42,30,10,20)), ANCHOR_INVALID);
    f.jdbc.update("UPDATE scheduled_jobs SET tenant_id=42 WHERE id=10");
    skipped(f.observer.observe(pending), ANCHOR_INVALID);
    f.jdbc.update("UPDATE scheduled_jobs SET tenant_id=41,task_type='COMMAND' WHERE id=10");
    skipped(f.observer.observe(pending), ANCHOR_INVALID);
    f.jdbc.update("UPDATE scheduled_jobs SET task_type='EXPORT' WHERE id=10");
    f.jdbc.update("UPDATE export_jobs SET tenant_id=42 WHERE id=20");
    skipped(f.observer.observe(pending), ANCHOR_INVALID);
    f.jdbc.update("UPDATE export_jobs SET tenant_id=41,created_at=NULL WHERE id=20");
    skipped(f.observer.observe(pending), ANCHOR_INVALID);
    f.jdbc.update("UPDATE export_jobs SET created_at=CURRENT_TIMESTAMP,status='RUNNING',approval_state='PENDING' WHERE id=20");
    skipped(f.observer.observe(pending), ANCHOR_INVALID);
    f.childState("PENDING_APPROVAL", "PENDING");
    f.jdbc.update("UPDATE scheduled_job_runs SET related_entity_type='export' WHERE id=30");
    skipped(f.observer.observe(pending), ANCHOR_INVALID);
    f.jdbc.update("UPDATE scheduled_job_runs SET related_entity_type='EXPORT',related_entity_id=99 WHERE id=30");
    skipped(f.observer.observe(pending), ANCHOR_INVALID);
    f.jdbc.update("UPDATE scheduled_job_runs SET related_entity_id=NULL,related_entity_type=NULL,status='UNKNOWN' WHERE id=30");
    skipped(f.observer.observe(f.child(LATE_CHILD_TERMINAL, REJECTED)), ANCHOR_INVALID);
    skipped(f.observer.observe(f.parent(PARENT_UNKNOWN, UNKNOWN, 20L)), ANCHOR_INVALID);
    f.jdbc.update("UPDATE scheduled_job_runs SET related_entity_type='COMMAND' WHERE id=30");
    skipped(f.observer.observe(f.parent(PARENT_UNKNOWN, UNKNOWN, null)), ANCHOR_INVALID);
  }

  @Test void fullContextRestoredOnSuccessSkipAndStorageFailureWithoutWrites() {
    TenantContext.set(999L); TenantContext.setGame(91L); TenantContext.setEnvironment(92L);
    TenantContext.setZone(93L); TenantContext.setTrace("old-trace"); TenantContext.setActor("old-actor");
    var oldTenant = TenantContext.snapshot();
    var security = SecurityContextHolder.createEmptyContext();
    security.setAuthentication(new UsernamePasswordAuthenticationToken("old", "private", List.of()));
    SecurityContextHolder.setContext(security);
    Object before = f.snapshot();
    value(f.observer.observe(f.parent(APPROVAL_PENDING, SUBMITTED, 20L)));
    assertThat(f.seenTenant.get()).isEqualTo(new TenantContext.Snapshot(41L, null, null, null, null, null));
    assertThat(f.cleanSecurity).isTrue(); assertThat(f.freshReadOnly).isTrue();
    assertThat(TenantContext.snapshot()).isEqualTo(oldTenant); assertThat(SecurityContextHolder.getContext()).isSameAs(security);
    skipped(f.observer.observe(new LegacyApprovalPendingObservation(41,30,11,20)), ANCHOR_INVALID);
    f.fail.set(true);
    assertThatThrownBy(() -> f.observer.observe(f.parent(APPROVAL_PENDING, SUBMITTED, 20L)))
        .isInstanceOfSatisfying(LegacyApprovalObservationException.class, e -> {
          assertThat(e.reason()).isEqualTo(LegacyApprovalObservationException.Reason.PREPARE_FAILED);
          assertThat(e.getMessage()).isEqualTo("PREPARE_FAILED"); assertThat(e.getCause()).isNull();
        });
    assertThat(TenantContext.snapshot()).isEqualTo(oldTenant); assertThat(SecurityContextHolder.getContext()).isSameAs(security);
    assertThat(f.snapshot()).isEqualTo(before);
  }

  @Test void suspendedOldSnapshotAndAfterCommitResourcesCannotPolluteNewRead() throws Exception {
    var outer = new TransactionTemplate(f.tx); outer.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
    var pool = Executors.newSingleThreadExecutor();
    try {
      outer.executeWithoutResult(tx -> {
        assertThat(f.jdbc.queryForObject("SELECT status FROM export_jobs WHERE id=20", String.class)).isEqualTo("PENDING_APPROVAL");
        try { pool.submit(() -> f.childState("RUNNING", "APPROVED")).get(10, TimeUnit.SECONDS); }
        catch (Exception e) { throw new AssertionError(e); }
        assertThat(f.jdbc.queryForObject("SELECT status FROM export_jobs WHERE id=20", String.class)).isEqualTo("PENDING_APPROVAL");
        skipped(f.observer.observe(f.parent(APPROVAL_PENDING, SUBMITTED, 20L)), PRECONDITION_NOT_MET);
        assertThat(value(f.observer.observe(f.child(APPROVAL_DECIDED, APPROVED))).childStatus()).isEqualTo(LegacyApprovalEvent.Child.RUNNING);
      });
      var committed = new AtomicReference<LegacyApprovalObservationResult>();
      outer.executeWithoutResult(tx -> {
        f.childState("SUCCEEDED", "APPROVED");
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
          @Override public void afterCommit() { committed.set(f.observer.observe(f.child(APPROVAL_DECIDED, APPROVED))); }
        });
      });
      assertThat(value(committed.get()).childStatus()).isEqualTo(LegacyApprovalEvent.Child.SUCCEEDED);
    } finally { pool.shutdownNow(); assertThat(pool.awaitTermination(10, TimeUnit.SECONDS)).isTrue(); }
  }
}
