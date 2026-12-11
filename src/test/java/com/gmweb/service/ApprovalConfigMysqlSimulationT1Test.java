package com.gmweb.service;

import static com.gmweb.service.LegacyApprovalCommitHooksTest.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.*;

import com.gmweb.approvaltarget.owner.ApprovalConfigPublicationGate;
import com.gmweb.approvaltarget.owner.ApprovalOwnerLocalReads;
import com.gmweb.approvaltarget.owner.ApprovalOwnerSnapshot.Kind;
import com.gmweb.approvaltarget.owner.ConfigLocalReadFixture;
import com.gmweb.approvaltarget.owner.ConfigSimulationT1Fixture;
import com.gmweb.approvaltarget.owner.ConfigSimulationT1Fixture.Published;
import com.gmweb.service.LegacyApprovalRecipientReader.AuthorizedReference;
import com.gmweb.service.LegacyApprovalRecipientReader.RoutePreparation;
import com.gmweb.service.LegacyApprovalRecipients.Reference;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** MySQL CONFIG simulation to real local T1; the other authority boundaries remain test doubles. */
@org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable(named = "GM_CONFIG_SIMULATION", matches = ".+")
class ApprovalConfigMysqlSimulationT1Test {
  private static final long TENANT = 42;
  private static final String INCARNATION = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa";
  private final LegacyApprovalCommitHooksTest platform = new LegacyApprovalCommitHooksTest();

  @BeforeAll static void startPlatform() throws Exception {
    assertNull(System.getenv("EVENT_HOOKS_MYSQL"), "platform fixture must use isolated in-memory H2");
    LegacyApprovalCommitHooksTest.setup();
  }

  @AfterAll static void closePlatform() throws Exception { LegacyApprovalCommitHooksTest.close(); }
  @BeforeEach void resetPlatform() { platform.clear(); }
  @AfterEach void clearContext() {
    LegacyApprovalEventSourceTest.t1Probe = null;
    platform.contextClean();
  }

  @Test void publishedEnabledConfigProducesImmutablePlanFromThePersistedValues() {
    try (var owners = new ConfigLocalReadFixture(false, true); var config = new ConfigSimulationT1Fixture()) {
      Published published = config.publish(true);
      var source = source();
      var result = commit(source, coordinator(config.gate(), owners.bridge(true)));
      assertEquals(LegacyApprovalT1Coordinator.Status.READY, result.status());
      assertEquals(0, config.activeReads(), "the successful CONFIG finish must also close its read");
      var plan = assertNotNullPlan(result);
      assertEquals(TENANT, plan.observation().tenantId());
      assertEquals(source.runId(), plan.observation().runId());
      assertEquals(source.childId(), plan.observation().exportId().longValue());
      assertEquals(TENANT, plan.config().tenantId());
      assertTrue(plan.config().enabled());
      assertEquals(published.binding().revision(), plan.config().revision());
      assertEquals(published.binding().fingerprint(), plan.config().fingerprint());
      assertEquals(published.binding().candidates().keySet(), plan.config().candidates().keySet());
      assertEquals(published.binding().tombstones(), plan.config().tombstones());
      assertEquals(List.of("target-42-7", "target-42-8"), plan.targets().stream()
          .map(target -> target.reference().binding().targetRef()).toList());
      var scoped = plan.sources().get(Kind.CONFIG);
      assertEquals(TENANT, scoped.tenantId());
      assertEquals(Kind.CONFIG, scoped.source().kind());
      assertEquals(published.source(), scoped.source().sourceId());
      assertEquals(published.scope(), scoped.source().scopeId());
      assertEquals(published.epoch(), scoped.source().epoch());
      assertEquals(published.generation(), scoped.source().semanticGeneration());
      assertEquals(published.digest(), scoped.source().digest());
      assertEquals(1, published.durableVersion());
      assertThrows(UnsupportedOperationException.class, () -> plan.targets().clear());
      assertThrows(UnsupportedOperationException.class, () -> plan.sources().clear());
      assertThrows(UnsupportedOperationException.class, () -> plan.config().candidates().clear());
      assertEquals(3, owners.ownerCaptures());
      assertEquals(3, owners.ownerFinishes());
      config.assertDurableUnchanged();
      owners.assertOwnerQuotaAvailable();
      assertNoMarker();
    }
  }

  @Test void publishedDisabledConfigFinishesWithoutReadingOtherOwners() {
    try (var owners = new ConfigLocalReadFixture(false, true); var config = new ConfigSimulationT1Fixture()) {
      Published published = config.publish(false);
      assertFalse(published.binding().enabled());
      assertEquals(TENANT, published.binding().tenantId());
      var result = commit(source(), coordinator(config.gate(), owners.bridge(true)));
      assertClosed(result, LegacyApprovalT1Coordinator.Status.DISABLED);
      assertEquals(0, config.activeReads());
      assertEquals(0, owners.ownerCaptures());
      assertEquals(0, owners.ownerFinishes());
      config.assertDurableUnchanged();
      owners.assertOwnerQuotaAvailable();
      assertNoMarker();
    }
  }

  @Test void defaultUnregisteredGateFailsInsteadOfClaimingDisabled() {
    try (var owners = new ConfigLocalReadFixture(false, true); var config = new ConfigSimulationT1Fixture()) {
      var result = commit(source(), coordinator(new ApprovalConfigPublicationGate(), owners.bridge(true)));
      assertClosed(result, LegacyApprovalT1Coordinator.Status.PREPARE_FAILED);
      assertEquals(0, config.activeReads());
      assertEquals(0, owners.ownerCaptures());
      config.assertDurableUnchanged();
      owners.assertOwnerQuotaAvailable();
      assertNoMarker();
    }
  }

  @Test void fenceAfterCopyBeforeFinishDiscardsStagedValues() throws Exception {
    try (var owners = new ConfigLocalReadFixture(false, true); var config = new ConfigSimulationT1Fixture()) {
      config.publish(true);
      var copied = new CountDownLatch(1);
      var release = new CountDownLatch(1);
      var bridge = spy(owners.bridge(true));
      doAnswer(call -> {
        Object real = call.callRealMethod();
        assertInstanceOf(ApprovalOwnerLocalReads.Completed.class, real);
        copied.countDown(); // CONFIG view and all real owner reads have completed; CONFIG finish has not run.
        if (!release.await(10, TimeUnit.SECONDS)) throw new AssertionError("CONFIG finish release timed out");
        return real;
      }).when(bridge).read(anyLong(), anyList());
      var source = source();
      var result = new AtomicReference<LegacyApprovalT1Coordinator.Result>();
      wire(coordinator(config.gate(), bridge), result);
      var executor = Executors.newSingleThreadExecutor();
      try {
        var future = executor.submit(() -> commitSource(source, result));
        assertTrue(copied.await(10, TimeUnit.SECONDS), "must pause after actual CONFIG and owner copies");
        assertNull(result.get());
        assertEquals(1, config.activeReads());
        assertEquals(3, owners.ownerCaptures());
        assertEquals(3, owners.ownerFinishes());
        config.fence();
        assertInstanceOf(ApprovalConfigPublicationGate.Unavailable.class, config.gate().open(TENANT));
        config.assertDurableUnchanged();
        release.countDown();
        future.get(10, TimeUnit.SECONDS);
        assertClosed(result.get(), LegacyApprovalT1Coordinator.Status.PREPARE_FAILED);
        assertEquals(0, config.activeReads(), "failed finish must close the same CONFIG read");
        config.assertDurableUnchanged();
      } finally {
        release.countDown();
        executor.shutdownNow();
        assertTrue(executor.awaitTermination(10, TimeUnit.SECONDS), "commit worker must terminate");
      }
      owners.assertOwnerQuotaAvailable();
      assertNoMarker();
    }
  }

  record Source(long childId, long runId, long jobId) {}

  Source source() {
    var child = platform.child("RUNNING", "APPROVED");
    var run = platform.run("UNKNOWN", child.getId());
    jdbc.update("UPDATE export_jobs SET tenant_id=? WHERE id=?", TENANT, child.getId());
    jdbc.update("UPDATE scheduled_job_runs SET tenant_id=? WHERE id=?", TENANT, run.getId());
    jdbc.update("UPDATE scheduled_jobs SET tenant_id=? WHERE id=?", TENANT, run.getJobId());
    return new Source(child.getId(), run.getId(), run.getJobId());
  }

  LegacyApprovalT1Coordinator coordinator(ApprovalConfigPublicationGate gate, ApprovalOwnerLocalReads owners) {
    var resolver = mock(LegacyApprovalRecipientResolver.class);
    when(resolver.prepareRoute(any())).thenAnswer(call -> route(call.getArgument(0)));
    return new LegacyApprovalT1Coordinator(LegacyApprovalT1CoordinatorTest.observerProxy(), resolver,
        new ApprovalConfigLocalReader(gate, owners));
  }

  LegacyApprovalT1Coordinator.Result commit(Source source, LegacyApprovalT1Coordinator coordinator) {
    var result = new AtomicReference<LegacyApprovalT1Coordinator.Result>();
    wire(coordinator, result);
    commitSource(source, result);
    return result.get();
  }

  private static void wire(LegacyApprovalT1Coordinator coordinator,
      AtomicReference<LegacyApprovalT1Coordinator.Result> result) {
    LegacyApprovalEventSourceTest.t1Probe = permit -> {
      assertFalse(TransactionSynchronizationManager.isActualTransactionActive());
      assertNull(result.getAndSet(coordinator.prepare(permit)), "source must be delivered once");
    };
  }

  private void commitSource(Source source, AtomicReference<LegacyApprovalT1Coordinator.Result> result) {
    platform.transaction().executeWithoutResult(status -> {
      assertEquals(1, failure.markFailed(TENANT, source.childId(), "controlled"));
      assertNull(result.get(), "the source permit is delivered only after commit");
    });
    assertEquals("FAILED", platform.status(source.childId()));
    assertNotNull(result.get());
  }

  /** Same recipient/identity substitute as the accepted coordinator component fixture. */
  private static RoutePreparation route(LegacyApprovalObservationResult observed) throws Exception {
    var observation = observed.observation();
    assertEquals(TENANT, observation.tenantId());
    var first = reference(7);
    var second = reference(8);
    var references = List.of(first, second);
    String version = "a".repeat(64);
    var snapshot = new UnauthorisedApprovalRoute.Snapshot(TENANT, "rev", version, true, true,
        UnauthorisedApprovalRoute.Status.CANDIDATES, UnauthorisedApprovalRoute.Error.NONE,
        List.of(first.binding(), second.binding()));
    var recipients = new LegacyApprovalRecipients(LegacyApprovalRecipients.Status.ELIGIBLE,
        observation, "rev", version, true, true, references);
    var identity = AuthorizedReference.class.getDeclaredConstructor(Reference.class, long.class, long.class, String.class);
    identity.setAccessible(true);
    var authorized = List.of(identity.newInstance(first, TENANT, 7L, INCARNATION),
        identity.newInstance(second, TENANT, 8L, INCARNATION));
    var route = RoutePreparation.class.getDeclaredConstructor(UnauthorisedApprovalRoute.Snapshot.class,
        LegacyApprovalRecipients.class, List.class);
    route.setAccessible(true);
    return route.newInstance(snapshot, recipients, authorized);
  }

  private static Reference reference(long user) {
    return new Reference(TENANT, user, new UnauthorisedApprovalRoute.Binding(TENANT, user,
        "target-42-" + user, UnauthorisedApprovalRoute.Channel.PRIVATE_WEBHOOK),
        Set.of(LegacyApprovalRecipients.Group.OPERATIONS), LegacyApprovalEvent.Entry.RUN_APPROVAL);
  }

  private static LegacyApprovalT1Plan assertNotNullPlan(LegacyApprovalT1Coordinator.Result result) {
    assertNotNull(result.plan());
    return result.plan();
  }

  static void assertClosed(LegacyApprovalT1Coordinator.Result result, LegacyApprovalT1Coordinator.Status status) {
    assertNotNull(result);
    assertEquals(status, result.status());
    assertNull(result.plan());
  }

  static void assertNoMarker() {
    assertEquals(0L, jdbc.queryForObject("SELECT COUNT(*) FROM scheduled_run_once_events", Long.class).longValue());
  }
}
