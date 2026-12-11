package com.gmweb.service;

import static com.gmweb.service.LegacyApprovalCommitHooksTest.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.gmweb.security.TenantContext;
import com.gmweb.repo.ExportJobRepository;
import java.util.ArrayList;
import java.util.List;
import java.time.Instant;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.*;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** The sink exists only in test sources and is reached solely through the production proxy. */
class LegacyApprovalEventSourceTest {
  static final List<LegacyApprovalSourcePermit.Value> seen = new ArrayList<>();
  static LegacyApprovalSourcePermit retained;
  static boolean probeLifecycle, failSink;
  static boolean probeNested;
  static long nestedChild;
  static LegacyApprovalSourcePermit outerPermit;
  static java.util.function.Consumer<LegacyApprovalSourcePermit> t1Probe;
  static class CountingBoundary extends LegacyApprovalSourceBoundary {
    CountingBoundary() { super(mock(LegacyApprovalT1Coordinator.class)); }

    @Override @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public void accept(LegacyApprovalSourcePermit permit) {
      assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
      assertThat(TransactionSynchronizationManager.hasResource(factory)).isFalse();
      assertThat(TransactionSynchronizationManager.hasResource(ds)).isFalse();
      assertThat(TenantContext.snapshot()).isEqualTo(new TenantContext.Snapshot(permit.tenantId(),null,null,null,null,null));
      assertThat(SecurityContextHolder.getContext().getAuthentication()).isNull();
      if (t1Probe != null) {
        t1Probe.accept(permit);
        return;
      }
      if (probeNested) {
        if (outerPermit == null) {
          outerPermit = permit;
          var enclosingTenant = TenantContext.snapshot();
          var enclosingSecurity = SecurityContextHolder.getContext();
          assertThat(failure.markFailed(1, nestedChild, "nested")).isOne();
          assertThat(TenantContext.snapshot()).isEqualTo(enclosingTenant);
          assertThat(SecurityContextHolder.getContext()).isSameAs(enclosingSecurity);
        } else {
          assertThatThrownBy(() -> outerPermit.consume(v -> { })).isInstanceOf(IllegalStateException.class);
        }
      }
      if (probeLifecycle) {
        if (retained != null) assertThatThrownBy(() -> retained.consume(v -> { }))
            .isInstanceOf(IllegalStateException.class);
        var wrongThread = new FutureTask<Throwable>(() -> {
          try { permit.consume(v -> { }); return null; } catch (Throwable failure) { return failure; }
        });
        new Thread(wrongThread, "source-wrong-thread").start();
        try { assertThat(wrongThread.get(5, TimeUnit.SECONDS)).isInstanceOf(IllegalStateException.class); }
        catch (Exception failure) { throw new AssertionError(failure); }
        retained = permit;
        assertThat(permit.toString()).isEqualTo("LegacyApprovalSourcePermit");
      }
      permit.consume(value -> {
        seen.add(value);
        if (probeLifecycle) assertThatThrownBy(() -> permit.consume(v -> { }))
            .isInstanceOf(IllegalStateException.class);
      });
      if (failSink) {
        TenantContext.set(777L); TenantContext.setTrace("residue");
        SecurityContextHolder.clearContext();
        throw new IllegalStateException("private controlled failure");
      }
    }
  }
  final LegacyApprovalCommitHooksTest fixture = new LegacyApprovalCommitHooksTest();
  @BeforeAll static void setup() throws Exception { LegacyApprovalCommitHooksTest.setup(); }
  @AfterAll static void close() throws Exception { LegacyApprovalCommitHooksTest.close(); }
  @BeforeEach void clear() {
    fixture.clear(); seen.clear(); retained = null; probeLifecycle = false; failSink = false;
    probeNested = false; outerPermit = null;
  }
  @AfterEach void contextClean() {
    t1Probe = null;
    probeLifecycle = false; failSink = false; probeNested = false; outerPermit = null;
    fixture.contextClean();
  }

  @Test void publicHintAndRecoveryCallsDoNotBecomeSources() {
    var child = fixture.child("PENDING_APPROVAL", "PENDING");
    var run = fixture.run("SUBMITTED", child.getId());
    var hint = LegacyApprovalHint.child(1, child.getId(), LegacyApprovalHint.Kind.APPROVAL_DECIDED,
        LegacyApprovalHint.Outcome.APPROVED);
    fixture.transaction().execute(status -> { hooks.register(hint); return null; });
    assertThat(received).containsExactly(hint);
    var request = new LegacyApprovalPendingObservation(1, run.getId(), run.getJobId(), child.getId());
    hooks.pending(request);
    hooks.pending(1, () -> request);
    context.getBean(ScheduledRunProtocol.class).observeSubmittedRecovery(1, run.getId());
    var observation = new LegacyApprovalObservation(1, run.getJobId(), run.getId(), child.getId(),
        LegacyApprovalEvent.Kind.APPROVAL_DECIDED, LegacyApprovalHint.Outcome.APPROVED,
        LegacyApprovalObservation.Source.COMMITTED_HINT, LegacyApprovalEvent.Parent.SUBMITTED,
        LegacyApprovalEvent.Child.PENDING_APPROVAL, LegacyApprovalEvent.Approval.PENDING,
        Instant.now(), false, LegacyApprovalEvent.Entry.ITEM);
    var result = LegacyApprovalObservationResult.observed(observation, null, null);
    var reader = mock(LegacyApprovalObservationReader.class);
    when(reader.read(hint)).thenReturn(result);
    assertThat(new LegacyApprovalEventObserver(reader).observe(hint)).isSameAs(result);
    var recipientReader = mock(LegacyApprovalRecipientReader.class);
    var binding = new UnauthorisedApprovalRoute.Binding(1, 2, "candidate", UnauthorisedApprovalRoute.Channel.PRIVATE_IM);
    var reference = new LegacyApprovalRecipients.Reference(1, 2, binding,
        java.util.Set.of(LegacyApprovalRecipients.Group.APPROVER), LegacyApprovalEvent.Entry.ITEM);
    var recipients = new LegacyApprovalRecipients(LegacyApprovalRecipients.Status.ELIGIBLE, observation,
        "revision", "version", true, true, List.of(reference));
    when(recipientReader.prepare(result)).thenReturn(recipients);
    when(recipientReader.configuredDialect()).thenReturn(com.gmweb.identity.store.BusinessUserIdentityReader.Dialect.H2);
    var route = LegacyApprovalRecipientReader.RoutePreparation.closed(LegacyApprovalRecipients.Status.NO_ROUTE);
    when(recipientReader.prepareRouteH2(result)).thenReturn(route);
    var resolver = new LegacyApprovalRecipientResolver(recipientReader);
    assertThat(resolver.resolve(result)).isSameAs(recipients);
    assertThat(resolver.prepareRoute(result)).isSameAs(route);
    assertThat(resolver.prepareRoute(LegacyApprovalObservationResult.skipped(
        LegacyApprovalObservationResult.Skip.ANCHOR_INVALID)).status())
        .isEqualTo(LegacyApprovalRecipients.Status.ANCHOR_INVALID);
    assertThat(pending).isEqualTo(3);
    assertThat(seen).isEmpty();
  }

  enum ChildCase { APPROVE, REJECT, EXPIRE, COMPLETE, FAIL }
  private LegacyApprovalSourcePermit.Value childValue(long child, LegacyApprovalHint.Kind kind,
      LegacyApprovalHint.Outcome outcome) {
    return new LegacyApprovalSourcePermit.Value(LegacyApprovalSourcePermit.Source.COMMITTED_HINT,
        1, null, null, child, kind, outcome);
  }

  @ParameterizedTest @EnumSource(ChildCase.class)
  void childWritesEmitExactCommittedValuesOnlyOnce(ChildCase action) {
    var child = fixture.child(action == ChildCase.COMPLETE || action == ChildCase.FAIL ? "RUNNING" : "PENDING_APPROVAL",
        action == ChildCase.COMPLETE || action == ChildCase.FAIL ? "APPROVED" : "PENDING");
    if (action == ChildCase.EXPIRE) {
      exports.approve(child.getId(), true, "operator");
      seen.clear(); received.clear();
      jdbc.update("UPDATE export_jobs SET approval_valid_until=DATEADD('SECOND', -60, CURRENT_TIMESTAMP(6)) WHERE id=?", child.getId());
    }
    fixture.transaction().execute(status -> {
      switch (action) {
        case APPROVE -> exports.approve(child.getId(), true, "operator");
        case REJECT -> exports.approve(child.getId(), false, "operator");
        case EXPIRE -> assertThat(expiry.expireIfDue(1, child.getId())).isTrue();
        case COMPLETE -> completion.complete(1, child.getId(), fixture.draft(child), "token");
        case FAIL -> assertThat(failure.markFailed(1, child.getId(), "private")).isOne();
      }
      assertThat(seen).isEmpty(); assertThat(received).isEmpty(); return null;
    });
    var id = child.getId();
    switch (action) {
      case APPROVE -> {
        assertThat(seen).containsExactly(childValue(id, LegacyApprovalHint.Kind.APPROVAL_DECIDED, LegacyApprovalHint.Outcome.APPROVED));
        assertThat(fixture.status(id)).isEqualTo("PENDING"); exports.approve(id, true, "operator");
      }
      case REJECT -> {
        assertThat(seen).containsExactly(childValue(id, LegacyApprovalHint.Kind.APPROVAL_DECIDED, LegacyApprovalHint.Outcome.REJECTED),
            childValue(id, LegacyApprovalHint.Kind.LATE_CHILD_TERMINAL, LegacyApprovalHint.Outcome.REJECTED));
        assertThat(fixture.status(id)).isEqualTo("REJECTED"); exports.approve(id, false, "operator");
      }
      case EXPIRE -> {
        assertThat(seen).containsExactly(childValue(id, LegacyApprovalHint.Kind.APPROVAL_EXPIRED, LegacyApprovalHint.Outcome.EXPIRED),
            childValue(id, LegacyApprovalHint.Kind.LATE_CHILD_TERMINAL, LegacyApprovalHint.Outcome.EXPIRED));
        assertThat(fixture.status(id)).isEqualTo("REJECTED"); assertThat(expiry.expireIfDue(1, id)).isFalse();
      }
      case COMPLETE -> {
        assertThat(seen).containsExactly(childValue(id, LegacyApprovalHint.Kind.LATE_CHILD_TERMINAL, LegacyApprovalHint.Outcome.SUCCEEDED));
        assertThat(fixture.status(id)).isEqualTo("SUCCEEDED");
        assertThatThrownBy(() -> completion.complete(1, id, fixture.draft(child), "again")).isInstanceOf(RuntimeException.class);
      }
      case FAIL -> {
        assertThat(seen).containsExactly(childValue(id, LegacyApprovalHint.Kind.LATE_CHILD_TERMINAL, LegacyApprovalHint.Outcome.FAILED));
        assertThat(fixture.status(id)).isEqualTo("FAILED"); assertThat(failure.markFailed(1, id, "again")).isZero();
      }
    }
    assertThat(received).hasSameSizeAs(seen);
    assertThat(received.stream().map(LegacyApprovalHint::kind).toList())
        .containsExactlyElementsOf(seen.stream().map(LegacyApprovalSourcePermit.Value::kind).toList());
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM scheduled_run_once_events", Integer.class)).isZero();
  }

  enum ParentCase { SETTLE, UNKNOWN, UNKNOWN_SUBMITTING }
  @Test void consecutiveParentWritesCommitBothReceipts() {
    var child = fixture.child("PENDING_APPROVAL", "PENDING");
    var run = fixture.run("SUBMITTING", null);
    fixture.transaction().execute(status -> {
      var managedChild = children.findById(child.getId()).orElseThrow();
      managedChild.setRequestedBy("caller-pending-change");
      assertThat(parent.settleOk(run.getId(), 1, 1, "EXPORT", child.getId())).isOne();
      assertThat(parent.markUnknown(run.getId(), 1, 1, child.getId(), "private", Instant.now())).isOne();
      assertThat(managedChild.getRequestedBy()).isEqualTo("caller-pending-change");
      assertThat(jdbc.queryForObject("SELECT requested_by FROM export_jobs WHERE id=?", String.class, child.getId()))
          .isEqualTo("owner");
      assertThat(seen).isEmpty();
      assertThat(received).isEmpty();
      return null;
    });
    assertThat(jdbc.queryForObject("SELECT requested_by FROM export_jobs WHERE id=?", String.class, child.getId()))
        .isEqualTo("caller-pending-change");
    assertThat(runs.findById(run.getId()).orElseThrow().getStatus()).isEqualTo("UNKNOWN");
    assertThat(received).containsExactly(
        new LegacyApprovalHint(1, LegacyApprovalHint.Kind.APPROVAL_PENDING, null, run.getId(),
            run.getJobId(), child.getId(), LegacyApprovalHint.Change.UPDATED_ONE, LegacyApprovalHint.Outcome.SUBMITTED),
        new LegacyApprovalHint(1, LegacyApprovalHint.Kind.PARENT_UNKNOWN, null, run.getId(),
            run.getJobId(), child.getId(), LegacyApprovalHint.Change.UPDATED_ONE, LegacyApprovalHint.Outcome.UNKNOWN));
    assertThat(seen).containsExactly(
        new LegacyApprovalSourcePermit.Value(LegacyApprovalSourcePermit.Source.COMMITTED_HINT,
            1, run.getJobId(), run.getId(), child.getId(), LegacyApprovalHint.Kind.APPROVAL_PENDING,
            LegacyApprovalHint.Outcome.SUBMITTED),
        new LegacyApprovalSourcePermit.Value(LegacyApprovalSourcePermit.Source.COMMITTED_HINT,
            1, run.getJobId(), run.getId(), child.getId(), LegacyApprovalHint.Kind.PARENT_UNKNOWN,
            LegacyApprovalHint.Outcome.UNKNOWN));
  }

  enum OuterRollback { EXCEPTION, ROLLBACK_ONLY }
  @ParameterizedTest @EnumSource(OuterRollback.class)
  void consecutiveParentWritesNeverEscapeOuterRollback(OuterRollback mode) {
    var child = fixture.child("PENDING_APPROVAL", "PENDING");
    var run = fixture.run("SUBMITTING", null);
    Runnable work = () -> fixture.transaction().execute(status -> {
      assertThat(parent.settleOk(run.getId(), 1, 1, "EXPORT", child.getId())).isOne();
      assertThat(parent.markUnknown(run.getId(), 1, 1, child.getId(), "private", Instant.now())).isOne();
      assertThat(seen).isEmpty();
      assertThat(received).isEmpty();
      if (mode == OuterRollback.EXCEPTION) throw new IllegalStateException("rollback control");
      status.setRollbackOnly();
      return null;
    });
    if (mode == OuterRollback.EXCEPTION) assertThatThrownBy(work::run).isInstanceOf(IllegalStateException.class);
    else work.run();
    var stored = runs.findById(run.getId()).orElseThrow();
    assertThat(stored.getStatus()).isEqualTo("SUBMITTING");
    assertThat(stored.getRelatedEntityType()).isNull();
    assertThat(stored.getRelatedEntityId()).isNull();
    assertThat(seen).isEmpty();
    assertThat(received).isEmpty();
  }

  @Test void consecutiveCommandAssociationCannotCreateTrustedSource() {
    var child = fixture.child("PENDING_APPROVAL", "PENDING");
    var run = fixture.run("SUBMITTING", null);
    fixture.transaction().execute(status -> {
      assertThat(parent.settleOk(run.getId(), 1, 1, "COMMAND", child.getId())).isOne();
      assertThat(parent.markUnknown(run.getId(), 1, 1, child.getId(), "private", Instant.now())).isOne();
      assertThat(seen).isEmpty();
      assertThat(received).isEmpty();
      return null;
    });
    var stored = runs.findById(run.getId()).orElseThrow();
    assertThat(stored.getStatus()).isEqualTo("UNKNOWN");
    assertThat(stored.getRelatedEntityType()).isEqualTo("COMMAND");
    assertThat(received).containsExactly(new LegacyApprovalHint(1, LegacyApprovalHint.Kind.PARENT_UNKNOWN,
        null, run.getId(), run.getJobId(), child.getId(), LegacyApprovalHint.Change.UPDATED_ONE,
        LegacyApprovalHint.Outcome.UNKNOWN));
    assertThat(seen).isEmpty();
  }

  @Test void unknownUsesWrittenDefinitionEvenIfManagedDefinitionIsStale() {
    var child = fixture.child("PENDING_APPROVAL", "PENDING");
    var run = fixture.run("SUBMITTED", child.getId());
    fixture.transaction().execute(status -> {
      assertThat(jobs.findById(run.getJobId()).orElseThrow().getTaskType()).isEqualTo("EXPORT");
      assertThat(jdbc.update("UPDATE scheduled_jobs SET task_type='COMMAND' WHERE id=?", run.getJobId())).isOne();
      assertThat(parent.markUnknown(run.getId(), 1, 1, child.getId(), "private", Instant.now())).isOne();
      assertThat(seen).isEmpty();
      assertThat(received).isEmpty();
      return null;
    });
    assertThat(runs.findById(run.getId()).orElseThrow().getStatus()).isEqualTo("UNKNOWN");
    assertThat(received).hasSize(1); // Preserve the old managed-entity hint behaviour.
    assertThat(seen).isEmpty();
  }

  @Test void submittingUnknownReadsActualNullableAssociation() {
    var child = fixture.child("PENDING_APPROVAL", "PENDING");
    var run = fixture.run("SUBMITTING", null);
    fixture.transaction().execute(status -> {
      assertThat(runs.findById(run.getId()).orElseThrow().getRelatedEntityId()).isNull();
      // Controlled preparation: the real UPDATE retains SUBMITTING but changes the stored association.
      assertThat(jdbc.update("UPDATE scheduled_job_runs SET related_entity_type='EXPORT', related_entity_id=? WHERE id=?",
          child.getId(), run.getId())).isOne();
      assertThat(parent.markUnknownFromSubmitting(run.getId(), 1, 1, Instant.now())).isOne();
      assertThat(seen).isEmpty();
      assertThat(received).isEmpty();
      return null;
    });
    var stored = runs.findById(run.getId()).orElseThrow();
    assertThat(stored.getStatus()).isEqualTo("UNKNOWN");
    assertThat(stored.getRelatedEntityId()).isEqualTo(child.getId());
    assertThat(received).containsExactly(new LegacyApprovalHint(1, LegacyApprovalHint.Kind.PARENT_UNKNOWN,
        null, run.getId(), run.getJobId(), null, LegacyApprovalHint.Change.UPDATED_ONE,
        LegacyApprovalHint.Outcome.UNKNOWN));
    assertThat(seen).containsExactly(new LegacyApprovalSourcePermit.Value(
        LegacyApprovalSourcePermit.Source.COMMITTED_HINT, 1, run.getJobId(), run.getId(), child.getId(),
        LegacyApprovalHint.Kind.PARENT_UNKNOWN, LegacyApprovalHint.Outcome.UNKNOWN));
  }

  enum StaleDefinitionCase { SETTLE, UNKNOWN_SUBMITTING }
  @ParameterizedTest @EnumSource(StaleDefinitionCase.class)
  void staleManagedDefinitionCannotAuthenticateOtherParentWrites(StaleDefinitionCase action) {
    var child = fixture.child("PENDING_APPROVAL", "PENDING");
    var run = fixture.run("SUBMITTING", null);
    fixture.transaction().execute(status -> {
      assertThat(jobs.findById(run.getJobId()).orElseThrow().getTaskType()).isEqualTo("EXPORT");
      assertThat(jdbc.update("UPDATE scheduled_jobs SET task_type='COMMAND' WHERE id=?", run.getJobId())).isOne();
      if (action == StaleDefinitionCase.SETTLE)
        assertThat(parent.settleOk(run.getId(), 1, 1, "EXPORT", child.getId())).isOne();
      else assertThat(parent.markUnknownFromSubmitting(run.getId(), 1, 1, Instant.now())).isOne();
      assertThat(seen).isEmpty();
      assertThat(received).isEmpty();
      return null;
    });
    assertThat(runs.findById(run.getId()).orElseThrow().getStatus())
        .isEqualTo(action == StaleDefinitionCase.SETTLE ? "SUBMITTED" : "UNKNOWN");
    assertThat(received).hasSize(1); // Old hint semantics intentionally remain unchanged.
    assertThat(seen).isEmpty();
  }

  private int writeParent(ParentCase action, long run, long child) {
    return switch (action) {
      case SETTLE -> parent.settleOk(run, 1, 1, "EXPORT", child);
      case UNKNOWN -> parent.markUnknown(run, 1, 1, child, "private", Instant.now());
      case UNKNOWN_SUBMITTING -> parent.markUnknownFromSubmitting(run, 1, 1, Instant.now());
    };
  }
  @ParameterizedTest @EnumSource(ParentCase.class)
  void parentWritesBindTheWrittenRunAndExportDefinition(ParentCase action) {
    var child = fixture.child("PENDING_APPROVAL", "PENDING");
    var run = fixture.run(action == ParentCase.UNKNOWN ? "SUBMITTED" : "SUBMITTING",
        action == ParentCase.UNKNOWN ? child.getId() : null);
    fixture.transaction().execute(status -> {
      assertThat(writeParent(action, run.getId(), child.getId())).isOne();
      assertThat(seen).isEmpty(); return null;
    });
    var expected = new LegacyApprovalSourcePermit.Value(LegacyApprovalSourcePermit.Source.COMMITTED_HINT,
        1, run.getJobId(), run.getId(), action == ParentCase.UNKNOWN_SUBMITTING ? null : child.getId(),
        action == ParentCase.SETTLE ? LegacyApprovalHint.Kind.APPROVAL_PENDING : LegacyApprovalHint.Kind.PARENT_UNKNOWN,
        action == ParentCase.SETTLE ? LegacyApprovalHint.Outcome.SUBMITTED : LegacyApprovalHint.Outcome.UNKNOWN);
    assertThat(seen).containsExactly(expected); assertThat(received).hasSize(1);
    assertThat(runs.findById(run.getId()).orElseThrow().getStatus())
        .isEqualTo(action == ParentCase.SETTLE ? "SUBMITTED" : "UNKNOWN");
    assertThat(writeParent(action, run.getId(), child.getId())).isZero();
    var command = fixture.run(action == ParentCase.UNKNOWN ? "SUBMITTED" : "SUBMITTING",
        action == ParentCase.UNKNOWN ? child.getId() : null);
    jdbc.update("UPDATE scheduled_jobs SET task_type='COMMAND' WHERE id=?", command.getJobId());
    assertThat(writeParent(action, command.getId(), child.getId())).isOne();
    assertThat(seen).containsExactly(expected); assertThat(received).hasSize(1);
  }

  @ParameterizedTest @EnumSource(value = ParentCase.class, names = {"UNKNOWN", "UNKNOWN_SUBMITTING"})
  void mismatchedParentTypeCannotAcquireTrustedSource(ParentCase action) {
    var child = fixture.child("PENDING_APPROVAL", "PENDING");
    var run = fixture.run(action == ParentCase.UNKNOWN ? "SUBMITTED" : "SUBMITTING", child.getId());
    jdbc.update("UPDATE scheduled_job_runs SET related_entity_type='COMMAND' WHERE id=?", run.getId());
    assertThat(writeParent(action, run.getId(), child.getId())).isOne();
    assertThat(runs.findById(run.getId()).orElseThrow().getStatus()).isEqualTo("UNKNOWN");
    assertThat(received).hasSize(1); // The previously accepted hint behaviour is unchanged.
    assertThat(seen).isEmpty();
  }

  @Test void submittingUnknownKeepsActualExportAnchorAndOtherTypeIsClosed() {
    var child = fixture.child("PENDING_APPROVAL", "PENDING");
    var linked = fixture.run("SUBMITTING", child.getId());
    assertThat(parent.markUnknownFromSubmitting(linked.getId(), 1, 1, Instant.now())).isOne();
    assertThat(seen).containsExactly(new LegacyApprovalSourcePermit.Value(
        LegacyApprovalSourcePermit.Source.COMMITTED_HINT, 1, linked.getJobId(), linked.getId(), child.getId(),
        LegacyApprovalHint.Kind.PARENT_UNKNOWN, LegacyApprovalHint.Outcome.UNKNOWN));
    assertThat(received).hasSize(1);
    var command = fixture.run("SUBMITTING", null);
    assertThat(parent.settleOk(command.getId(), 1, 1, "COMMAND", child.getId())).isOne();
    assertThat(seen).hasSize(1); assertThat(received).hasSize(1);
  }

  @ParameterizedTest @EnumSource(value = LegacyApprovalHint.Outcome.class, names = {"SUCCEEDED", "FAILED"})
  void manualRequiresNewCommitsEvenWhenCallerRollsBack(LegacyApprovalHint.Outcome outcome) {
    var child = fixture.child(outcome.name(), "APPROVED");
    var run = fixture.run("UNKNOWN", child.getId());
    fixture.transaction().execute(status -> {
      manual.resolve(ScheduledUnknownResolveIdentity.current(), run.getId(), 1, outcome.name(), "checked");
      assertThat(seen).containsExactly(new LegacyApprovalSourcePermit.Value(
          LegacyApprovalSourcePermit.Source.COMMITTED_HINT, 1, run.getJobId(), run.getId(), child.getId(),
          LegacyApprovalHint.Kind.MANUAL_RESOLVED, outcome));
      status.setRollbackOnly(); return null;
    });
    assertThat(runs.findById(run.getId()).orElseThrow().getStatus()).isEqualTo(outcome.name());
    assertThat(received).hasSize(1);
    assertThatThrownBy(() -> manual.resolve(ScheduledUnknownResolveIdentity.current(), run.getId(), 1, outcome.name(), "checked"))
        .isInstanceOf(ScheduledUnknownResolveException.class);
    assertThat(seen).hasSize(1);
  }

  @Test void nonExportManualResolutionDoesNotCreateSource() {
    var run = fixture.run("UNKNOWN", null);
    jdbc.update("UPDATE scheduled_jobs SET task_type='QUERY_REFRESH' WHERE id=?", run.getJobId());
    manual.resolve(ScheduledUnknownResolveIdentity.current(), run.getId(), 1, "SUCCEEDED", "checked");
    assertThat(runs.findById(run.getId()).orElseThrow().getStatus()).isEqualTo("SUCCEEDED");
    assertThat(seen).isEmpty(); assertThat(received).isEmpty();
  }

  @Test void actualCompletionUpdateZeroRollsBackFactsWithoutSource() {
    var child = fixture.child("RUNNING", "APPROVED");
    LegacyExportArtifactCompletionService original = org.springframework.test.util.AopTestUtils.getTargetObject(completion);
    var realSql = (com.gmweb.repo.LegacyExportArtifactSql) ReflectionTestUtils.getField(original, "sql");
    var facts = (com.gmweb.repo.LegacyExportArtifactFactRepository) ReflectionTestUtils.getField(original, "facts");
    var sql = spy(realSql);
    var rows = new java.util.concurrent.atomic.AtomicInteger(-1);
    doAnswer(invocation -> {
      // Test-only interference inside the transaction; the real completion SQL must now affect zero rows.
      jdbc.update("UPDATE export_jobs SET status='FAILED' WHERE tenant_id=1 AND id=?", child.getId());
      int changed = (Integer) invocation.callRealMethod(); rows.set(changed); return changed;
    }).when(sql).markSucceeded(eq(1L), eq(child.getId()), anyString(), anyInt(),
        anyString(), anyString(), anyLong(), anyLong());
    var target = new LegacyExportArtifactCompletionService(sql, facts, children, 900);
    ReflectionTestUtils.setField(target, "commitHooks", hooks);
    ReflectionTestUtils.setField(target, "sourceDispatcher", context.getBean(LegacyApprovalSourceDispatcher.class));
    var proxy = new org.springframework.aop.framework.ProxyFactory(target);
    proxy.addAdvice(new org.springframework.transaction.interceptor.TransactionInterceptor(tx,
        new org.springframework.transaction.annotation.AnnotationTransactionAttributeSource()));
    var owner = (LegacyExportArtifactCompletionService) proxy.getProxy();
    assertThatThrownBy(() -> owner.complete(1, child.getId(), fixture.draft(child), "token"))
        .isInstanceOf(LegacyExportArtifactFactsException.class);
    assertThat(rows.get()).isZero(); assertThat(fixture.status(child.getId())).isEqualTo("RUNNING");
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM legacy_export_artifact_facts WHERE export_job_id=?",
        Integer.class, child.getId())).isZero();
    assertThat(seen).isEmpty(); assertThat(received).isEmpty();
  }

  @Test void transactionFailuresNeverActivateReceipt() {
    var child = fixture.child("RUNNING", "APPROVED");
    fixture.transaction().execute(status -> { failure.markFailed(1, child.getId(), "private"); status.setRollbackOnly(); return null; });
    assertThatThrownBy(() -> fixture.transaction().execute(status -> {
      failure.markFailed(1, child.getId(), "private"); throw new IllegalStateException("rollback");
    })).isInstanceOf(IllegalStateException.class);
    assertThatThrownBy(() -> fixture.transaction().execute(status -> {
      failure.markFailed(1, child.getId(), "private"); commitFault = true; return null;
    })).isInstanceOf(RuntimeException.class);
    assertThat(fixture.status(child.getId())).isEqualTo("RUNNING");
    assertThat(seen).isEmpty(); assertThat(received).isEmpty();
    var decision = fixture.child("PENDING_APPROVAL", "PENDING");
    jdbc.execute("ALTER TABLE audit_logs ADD CONSTRAINT source_reject CHECK (action <> 'EXPORT_APPROVED')");
    try { assertThatThrownBy(() -> exports.approve(decision.getId(), true, "operator")).isInstanceOf(RuntimeException.class); }
    finally { jdbc.execute("ALTER TABLE audit_logs DROP CONSTRAINT source_reject"); }
    assertThat(fixture.status(decision.getId())).isEqualTo("PENDING_APPROVAL");
    assertThat(seen).isEmpty(); assertThat(received).isEmpty();

    var expiring = fixture.child("PENDING_APPROVAL", "PENDING");
    exports.approve(expiring.getId(), true, "operator"); seen.clear(); received.clear();
    jdbc.update("UPDATE export_jobs SET approval_valid_until=DATEADD('SECOND', -60, CURRENT_TIMESTAMP(6)) WHERE id=?", expiring.getId());
    jdbc.execute("ALTER TABLE audit_logs ADD CONSTRAINT source_expiry_reject CHECK (action <> 'EXPORT_APPROVAL_EXPIRED')");
    try { assertThatThrownBy(() -> expiry.expireIfDue(1, expiring.getId())).isInstanceOf(RuntimeException.class); }
    finally { jdbc.execute("ALTER TABLE audit_logs DROP CONSTRAINT source_expiry_reject"); }
    assertThat(fixture.status(expiring.getId())).isEqualTo("PENDING");
    assertThat(seen).isEmpty(); assertThat(received).isEmpty();

    var completed = fixture.child("SUCCEEDED", "APPROVED");
    var unresolved = fixture.run("UNKNOWN", completed.getId());
    jdbc.execute("ALTER TABLE audit_logs ADD CONSTRAINT source_manual_reject CHECK (action <> 'SCHED_MANUAL_RESOLVE')");
    try { assertThatThrownBy(() -> manual.resolve(ScheduledUnknownResolveIdentity.current(), unresolved.getId(), 1, "SUCCEEDED", "checked"))
        .isInstanceOf(RuntimeException.class); }
    finally { jdbc.execute("ALTER TABLE audit_logs DROP CONSTRAINT source_manual_reject"); }
    assertThat(runs.findById(unresolved.getId()).orElseThrow().getStatus()).isEqualTo("UNKNOWN");
    assertThat(seen).isEmpty(); assertThat(received).isEmpty();
  }

  @Test void livePermitIsSingleUseSameThreadAndCannotBeReused() {
    probeLifecycle = true;
    var first = fixture.child("RUNNING", "APPROVED");
    failure.markFailed(1, first.getId(), "private");
    var old = retained;
    assertThatThrownBy(() -> old.consume(v -> { })).isInstanceOf(IllegalStateException.class);
    var dispatcher = context.getBean(LegacyApprovalSourceDispatcher.class);
    assertThatThrownBy(() -> dispatcher.afterCommit((LegacyApprovalWriteReceipt) old)).isInstanceOf(IllegalStateException.class);
    fixture.transaction().execute(status -> {
      assertThatThrownBy(() -> dispatcher.afterCommit((LegacyApprovalWriteReceipt) old)).isInstanceOf(IllegalStateException.class);
      return null;
    });
    var second = fixture.child("RUNNING", "APPROVED");
    failure.markFailed(1, second.getId(), "private");
    assertThat(seen).hasSize(2); assertThat(received).hasSize(2);
    assertThatThrownBy(() -> retained.consume(v -> { })).isInstanceOf(IllegalStateException.class);
  }

  @Test void nestedInvocationCannotConsumeAnotherLivePermit() {
    var outer = fixture.child("RUNNING", "APPROVED");
    var inner = fixture.child("RUNNING", "APPROVED");
    var before = TenantContext.snapshot(); var security = SecurityContextHolder.getContext();
    nestedChild = inner.getId(); probeNested = true;
    assertThat(failure.markFailed(1, outer.getId(), "outer")).isOne();
    assertThat(seen).containsExactly(
        childValue(inner.getId(), LegacyApprovalHint.Kind.LATE_CHILD_TERMINAL, LegacyApprovalHint.Outcome.FAILED),
        childValue(outer.getId(), LegacyApprovalHint.Kind.LATE_CHILD_TERMINAL, LegacyApprovalHint.Outcome.FAILED));
    assertThat(received).hasSize(2);
    assertThat(TenantContext.snapshot()).isEqualTo(before);
    assertThat(SecurityContextHolder.getContext()).isSameAs(security);
  }

  @Test void bypassFailureCannotChangeCommitOrCallerContext() {
    failSink = true;
    var before = TenantContext.snapshot(); var security = SecurityContextHolder.getContext();
    var child = fixture.child("RUNNING", "APPROVED");
    assertThat(failure.markFailed(1, child.getId(), "private")).isOne();
    assertThat(fixture.status(child.getId())).isEqualTo("FAILED");
    assertThat(seen).hasSize(1); assertThat(received).hasSize(1);
    assertThat(TenantContext.snapshot()).isEqualTo(before);
    assertThat(SecurityContextHolder.getContext()).isSameAs(security);
  }

  private ScheduledRunProtocol recoveryProtocol() {
    var protocol = spy(new ScheduledRunProtocol(jobs, runs, null, null, children,
        null, null, null, null, mock(AuditService.class), null, null, 300, 5));
    ReflectionTestUtils.setField(protocol, "commitHooks", hooks);
    ReflectionTestUtils.setField(protocol, "parentWriter", parent);
    return protocol;
  }
  private ScheduledJobRecoveryService recovery(ScheduledRunProtocol protocol, ExportJobRepository exports) {
    var service = new ScheduledJobRecoveryService(jobs, runs, null, protocol, null, "source", 60, 5, true);
    ReflectionTestUtils.setField(service, "sourceDispatcher", context.getBean(LegacyApprovalSourceDispatcher.class));
    ReflectionTestUtils.setField(service, "exportJobs", exports);
    return service;
  }
  private void expireLease(long id) {
    jdbc.update("UPDATE scheduled_job_runs SET lease_until=? WHERE id=?",
        java.sql.Timestamp.from(Instant.now().minusSeconds(60)), id);
  }
  private LegacyApprovalSourcePermit.Value recoveryValue(long job, long run, long child) {
    return new LegacyApprovalSourcePermit.Value(LegacyApprovalSourcePermit.Source.RECOVERY_CURRENT,
        1, job, run, child, LegacyApprovalHint.Kind.APPROVAL_PENDING, null);
  }

  @Test void distinctNormalRecoveriesCanUseTheSameEventKey() {
    var child = fixture.child("PENDING_APPROVAL", "PENDING");
    var run = fixture.run("SUBMITTED", child.getId());
    var protocol = recoveryProtocol(); var service = recovery(protocol, children);
    var before = TenantContext.snapshot(); var security = SecurityContextHolder.getContext();
    expireLease(run.getId());
    assertThat(service.recoverRun(1, run.getId())).isOne();
    assertThat(service.recoverRun(1, run.getId())).isZero();
    assertThat(seen).hasSize(1); assertThat(pending).isOne();
    expireLease(run.getId());
    assertThat(service.recoverRun(1, run.getId())).isOne();
    var expected = recoveryValue(run.getJobId(), run.getId(), child.getId());
    assertThat(seen).containsExactly(expected, expected);
    assertThat(pending).isEqualTo(2); assertThat(received).isEmpty();
    verify(protocol, times(2)).settleFromChild(1, run.getId(), "scheduler-recovery");
    assertThat(runs.findById(run.getId()).orElseThrow().getStatus()).isEqualTo("SUBMITTED");
    assertThat(TenantContext.snapshot()).isEqualTo(before);
    assertThat(SecurityContextHolder.getContext()).isSameAs(security);
  }

  @Test void realRecoveryRunsT1AndSettlesAfterPreparationFailure() {
    var child = fixture.child("PENDING_APPROVAL", "PENDING");
    var run = fixture.run("SUBMITTED", child.getId());
    var observer = LegacyApprovalT1CoordinatorTest.observerProxy();
    var resolver = mock(LegacyApprovalRecipientResolver.class);
    when(resolver.prepareRoute(any())).thenAnswer(invocation -> {
      LegacyApprovalObservationResult observed = invocation.getArgument(0);
      assertThat(observed.observation().source()).isEqualTo(LegacyApprovalObservation.Source.RECOVERY_CURRENT);
      assertThat(observed.observation().committedOutcome()).isNull();
      assertThat(observed.observation().runId()).isEqualTo(run.getId());
      TenantContext.setTrace("temporary");
      SecurityContextHolder.clearContext();
      throw new IllegalStateException("private diagnostic");
    });
    var config = mock(ApprovalConfigLocalReader.class);
    var coordinator = new LegacyApprovalT1Coordinator(observer, resolver, config);
    t1Probe = permit -> assertThat(coordinator.prepare(permit).status())
        .isEqualTo(LegacyApprovalT1Coordinator.Status.PREPARE_FAILED);
    var protocol = recoveryProtocol();
    var before = TenantContext.snapshot();
    var security = SecurityContextHolder.getContext();
    expireLease(run.getId());
    assertThat(recovery(protocol, children).recoverRun(1, run.getId())).isOne();
    verify(resolver).prepareRoute(any());
    verifyNoInteractions(config);
    verify(protocol).settleFromChild(1, run.getId(), "scheduler-recovery");
    assertThat(TenantContext.snapshot()).isEqualTo(before);
    assertThat(SecurityContextHolder.getContext()).isSameAs(security);
  }

  @Test void recoveryNeedsReclaimSubmittedAndMatchingTenantChildAndDefinition() {
    var child = fixture.child("PENDING_APPROVAL", "PENDING");
    var run = fixture.run("SUBMITTED", child.getId());
    var protocol = recoveryProtocol(); var service = recovery(protocol, children);
    expireLease(run.getId());
    assertThat(service.recoverRun(2, run.getId())).isZero();
    jdbc.update("UPDATE scheduled_job_runs SET status='QUEUED' WHERE id=?", run.getId());
    assertThat(service.recoverRun(1, run.getId())).isZero();
    assertThat(seen).isEmpty(); assertThat(pending).isZero();
    jdbc.update("UPDATE scheduled_job_runs SET status='SUBMITTED', lease_until=? WHERE id=?",
        java.sql.Timestamp.from(Instant.now().minusSeconds(60)), run.getId());
    jdbc.update("UPDATE scheduled_jobs SET task_type='COMMAND' WHERE id=?", run.getJobId());
    assertThat(service.recoverRun(1, run.getId())).isOne();
    assertThat(seen).isEmpty(); assertThat(pending).isZero();
    jdbc.update("UPDATE scheduled_jobs SET task_type='EXPORT' WHERE id=?", run.getJobId());
    jdbc.update("UPDATE export_jobs SET tenant_id=2 WHERE id=?", child.getId());
    expireLease(run.getId());
    assertThat(service.recoverRun(1, run.getId())).isOne();
    assertThat(seen).isEmpty(); assertThat(pending).isOne();
    assertThat(runs.findById(run.getId()).orElseThrow().getStatus()).isEqualTo("SUBMITTED");
    verify(protocol, times(2)).settleFromChild(1, run.getId(), "scheduler-recovery");
  }

  @Test void failedRecoveryPreparationAndSinkStillAllowRealSettlement() {
    var child = fixture.child("SUCCEEDED", "APPROVED");
    var run = fixture.run("SUBMITTED", child.getId());
    var protocol = recoveryProtocol();
    var broken = mock(ExportJobRepository.class, org.mockito.AdditionalAnswers.delegatesTo(children));
    doThrow(new IllegalStateException("private read failure"))
        .when(broken).findByTenantIdAndId(1L, child.getId());
    var service = recovery(protocol, broken); expireLease(run.getId());
    var before = TenantContext.snapshot(); var security = SecurityContextHolder.getContext();
    assertThat(service.recoverRun(1, run.getId())).isOne();
    assertThat(seen).isEmpty(); assertThat(pending).isOne();
    assertThat(runs.findById(run.getId()).orElseThrow().getStatus()).isEqualTo("SUCCEEDED");
    verify(protocol).settleFromChild(1, run.getId(), "scheduler-recovery");
    assertThat(TenantContext.snapshot()).isEqualTo(before);
    assertThat(SecurityContextHolder.getContext()).isSameAs(security);

    var pendingChild = fixture.child("PENDING_APPROVAL", "PENDING");
    var pendingRun = fixture.run("SUBMITTED", pendingChild.getId());
    failSink = true; expireLease(pendingRun.getId());
    assertThat(recovery(protocol, children).recoverRun(1, pendingRun.getId())).isOne();
    assertThat(seen).containsExactly(recoveryValue(pendingRun.getJobId(), pendingRun.getId(), pendingChild.getId()));
    verify(protocol).settleFromChild(1, pendingRun.getId(), "scheduler-recovery");
    assertThat(runs.findById(pendingRun.getId()).orElseThrow().getAttemptCount()).isOne();
    assertThat(TenantContext.snapshot()).isEqualTo(before);
    assertThat(SecurityContextHolder.getContext()).isSameAs(security);
  }

  @Test void recoveryPreparationRejectsCancelIntentAndNonPendingChild() {
    var child = fixture.child("PENDING_APPROVAL", "PENDING");
    var run = fixture.run("SUBMITTED", child.getId());
    var protocol = recoveryProtocol(); var service = recovery(protocol, children);
    expireLease(run.getId());
    jdbc.update("UPDATE scheduled_job_runs SET cancel_requested='requested' WHERE id=?", run.getId());
    assertThat(service.recoverRun(1, run.getId())).isOne();
    assertThat(seen).isEmpty(); assertThat(pending).isOne();
    verify(protocol).settleFromChild(1, run.getId(), "scheduler-recovery");

    var terminal = fixture.child("SUCCEEDED", "APPROVED");
    var terminalRun = fixture.run("SUBMITTED", terminal.getId()); expireLease(terminalRun.getId());
    assertThat(service.recoverRun(1, terminalRun.getId())).isOne();
    assertThat(seen).isEmpty(); assertThat(pending).isEqualTo(2);
    assertThat(runs.findById(terminalRun.getId()).orElseThrow().getStatus()).isEqualTo("SUCCEEDED");
  }

  @Test void recoveryRejectsNonPositiveTenantEvenWhenTheRowsMatch() {
    var child = fixture.child("PENDING_APPROVAL", "PENDING");
    var run = fixture.run("SUBMITTED", child.getId());
    jdbc.update("UPDATE export_jobs SET tenant_id=-1 WHERE id=?", child.getId());
    jdbc.update("UPDATE scheduled_jobs SET tenant_id=-1 WHERE id=?", run.getJobId());
    jdbc.update("UPDATE scheduled_job_runs SET tenant_id=-1 WHERE id=?", run.getId());
    expireLease(run.getId());
    var protocol = recoveryProtocol();
    assertThat(recovery(protocol, children).recoverRun(-1, run.getId())).isOne();
    verify(protocol).settleFromChild(-1, run.getId(), "scheduler-recovery");
    assertThat(seen).isEmpty(); assertThat(pending).isZero();
  }
}
