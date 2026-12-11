package com.gmweb.service;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.*;

import com.gmweb.approvaltarget.owner.ApprovalConfigPublicationGate;
import com.gmweb.approvaltarget.owner.ApprovalOwnerLocalReads;
import com.gmweb.approvaltarget.owner.ConfigLocalReadFixture;
import com.gmweb.approvaltarget.owner.ConfigSimulationT1Fixture;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** One finite source-fence simulation: real MySQL, Store, Gate and local T1; model leases and ACKs. */
@org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable(named = "GM_CONFIG_SIMULATION", matches = ".+")
class ApprovalConfigMysqlSimulationFenceT1Test {
  private final ApprovalConfigMysqlSimulationT1Test t1 = new ApprovalConfigMysqlSimulationT1Test();

  @BeforeAll static void startPlatform() throws Exception { ApprovalConfigMysqlSimulationT1Test.startPlatform(); }
  @AfterAll static void closePlatform() throws Exception { ApprovalConfigMysqlSimulationT1Test.closePlatform(); }
  @BeforeEach void resetPlatform() { t1.resetPlatform(); }
  @AfterEach void clearContext() { t1.clearContext(); }

  @Test void mixedAckAndExpiryFencePrecedesTheOnlyNewGenerationCommit() throws Exception {
    try (var owners = new ConfigLocalReadFixture(false, true); var config = new ConfigSimulationT1Fixture()) {
      var published = config.publish(true, 120);
      var firstSource = t1.source();
      var first = t1.commit(firstSource, t1.coordinator(config.gate(), owners.bridge(true)));
      assertEquals(LegacyApprovalT1Coordinator.Status.READY, first.status());
      var firstPlan = first.plan();
      assertNotNull(firstPlan);
      assertEquals(ApprovalConfigPreparedMapper.toPrepared(published.binding()), firstPlan.config());
      assertEquals(firstSource.runId(), firstPlan.observation().runId());
      assertEquals(firstSource.childId(), firstPlan.observation().exportId().longValue());
      assertEquals(List.of("target-42-7", "target-42-8"), firstPlan.targets().stream()
          .map(target -> target.reference().binding().targetRef()).toList());
      assertThrows(UnsupportedOperationException.class, () -> firstPlan.targets().clear());
      assertEquals(0, config.activeReads());
      config.issueUninstalledB();

      var copied = new CountDownLatch(1);
      var release = new CountDownLatch(1);
      var bridge = spy(owners.bridge(true));
      doAnswer(call -> {
        Object result = call.callRealMethod();
        assertInstanceOf(ApprovalOwnerLocalReads.Completed.class, result);
        copied.countDown();
        if (!release.await(10, TimeUnit.SECONDS)) throw new AssertionError("CONFIG finish release timed out");
        return result;
      }).when(bridge).read(anyLong(), anyList());
      var secondSource = t1.source();
      var executor = Executors.newSingleThreadExecutor();
      try {
        var future = executor.submit(() -> t1.commit(secondSource, t1.coordinator(config.gate(), bridge)));
        assertTrue(copied.await(10, TimeUnit.SECONDS), "actual CONFIG view and owner copies must complete first");
        assertFalse(future.isDone());
        assertEquals(1, config.activeReads());
        assertEquals(6, owners.ownerCaptures());
        assertEquals(6, owners.ownerFinishes());
        config.prepareFenceChange();
        config.beginFenceAndRejectRenewal();
        assertEquals(1, config.activeReads());
        config.fenceAAndAcknowledge();
        assertInstanceOf(ApprovalConfigPublicationGate.Unavailable.class, config.gate().open(42));
        release.countDown();
        var second = future.get(10, TimeUnit.SECONDS);
        ApprovalConfigMysqlSimulationT1Test.assertClosed(second, LegacyApprovalT1Coordinator.Status.PREPARE_FAILED);
        assertEquals(0, config.activeReads());
        assertSame(firstPlan, first.plan());
        assertEquals(LegacyApprovalT1Coordinator.Status.READY, first.status());
        assertEquals(ApprovalConfigPreparedMapper.toPrepared(published.binding()), first.plan().config());
        config.assertPendingAt79();
        config.commitAt80();
      } finally {
        release.countDown();
        executor.shutdownNow();
        assertTrue(executor.awaitTermination(10, TimeUnit.SECONDS), "T1 worker must terminate");
      }
      assertEquals(0, config.activeReads());
      owners.assertOwnerQuotaAvailable();
      ApprovalConfigMysqlSimulationT1Test.assertNoMarker();
    }
  }
}
