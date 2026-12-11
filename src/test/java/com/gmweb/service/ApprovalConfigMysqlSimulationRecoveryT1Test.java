package com.gmweb.service;

import static org.junit.jupiter.api.Assertions.*;

import com.gmweb.approvaltarget.owner.ApprovalConfigPublicationGate;
import com.gmweb.approvaltarget.owner.ApprovalConfigPublicationGate.ConfigRead;
import com.gmweb.approvaltarget.owner.ApprovalConfigPublicationGate.PresentView;
import com.gmweb.approvaltarget.owner.ApprovalOwnerSnapshot.Kind;
import com.gmweb.approvaltarget.owner.ConfigLocalReadFixture;
import com.gmweb.approvaltarget.owner.ConfigSimulationT1Fixture;
import com.gmweb.approvaltarget.owner.ConfigSimulationT1Fixture.Published;
import java.util.Set;
import java.util.stream.Collectors;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** Committed MySQL CAS without local installation, then simulated boot recovery into real T1. */
@org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable(named = "GM_CONFIG_SIMULATION", matches = ".+")
class ApprovalConfigMysqlSimulationRecoveryT1Test {
  private static final long TENANT = 42;
  private final ApprovalConfigMysqlSimulationT1Test t1 = new ApprovalConfigMysqlSimulationT1Test();

  @BeforeAll static void startPlatform() throws Exception { ApprovalConfigMysqlSimulationT1Test.startPlatform(); }
  @AfterAll static void closePlatform() throws Exception { ApprovalConfigMysqlSimulationT1Test.closePlatform(); }
  @BeforeEach void resetPlatform() { t1.resetPlatform(); }
  @AfterEach void clearContext() { t1.clearContext(); }

  @Test void committedWithoutInstallRecoversOnSimulatedNewBootAndProducesT1Plan() {
    try (var owners = new ConfigLocalReadFixture(false, true); var config = new ConfigSimulationT1Fixture()) {
      var oldGate = config.gate();
      Published persisted = config.failAfterCommittedCas();
      assertUnavailableThroughT1(oldGate, owners);
      assertEquals(0, config.activeReads());
      assertEquals(0, owners.ownerCaptures());

      config.retireAndStartRecovery();
      config.recoverCurrent();
      var recoveredGate = config.recoveryGate();
      assertInstanceOf(ApprovalConfigPublicationGate.Unavailable.class, oldGate.open(TENANT));
      try (var read = assertInstanceOf(ConfigRead.class, recoveredGate.open(TENANT))) {
        var view = assertInstanceOf(PresentView.class, read.view());
        assertEquals(persisted.binding(), view.binding(), "installed full binding must match persisted bytes");
        assertEquals(persisted.source(), view.source().sourceId());
        assertEquals(persisted.scope(), view.source().scopeId());
        assertEquals(persisted.epoch(), view.source().epoch());
        assertEquals(persisted.generation(), view.source().semanticGeneration());
        assertEquals(persisted.digest(), view.source().digest());
        read.finishRead();
      }
      assertEquals(0, config.activeRecoveryReads());

      var source = t1.source();
      var result = t1.commit(source, t1.coordinator(recoveredGate, owners.bridge(true)));
      assertNotNull(result);
      assertEquals(LegacyApprovalT1Coordinator.Status.READY, result.status());
      var plan = result.plan();
      assertNotNull(plan);
      assertEquals(TENANT, plan.observation().tenantId());
      assertEquals(source.runId(), plan.observation().runId());
      assertEquals(source.childId(), plan.observation().exportId().longValue());
      assertEquals(ApprovalConfigPreparedMapper.toPrepared(persisted.binding()), plan.config(),
          "all binding fields, candidates and tombstones must match the persisted binding");
      var scoped = plan.sources().get(Kind.CONFIG);
      assertEquals(TENANT, scoped.tenantId());
      assertEquals(Kind.CONFIG, scoped.source().kind());
      assertEquals(persisted.source(), scoped.source().sourceId());
      assertEquals(persisted.scope(), scoped.source().scopeId());
      assertEquals(persisted.epoch(), scoped.source().epoch());
      assertEquals(persisted.generation(), scoped.source().semanticGeneration());
      assertEquals(persisted.digest(), scoped.source().digest());
      assertEquals(1, persisted.durableVersion());
      assertEquals(Set.of("target-42-7", "target-42-8"), plan.targets().stream()
          .map(target -> target.reference().binding().targetRef()).collect(Collectors.toSet()));
      for (var target : plan.targets()) {
        String ref = target.reference().binding().targetRef();
        assertEquals(plan.config().candidates().get(ref), target.candidate());
        assertEquals(ApprovalConfigPreparedMapper.toCandidate(persisted.binding().candidates().get(ref)),
            target.candidate(), "each complete target must match persisted semantics");
      }
      assertEquals(3, owners.ownerCaptures());
      assertEquals(3, owners.ownerFinishes());
      assertEquals(0, config.activeReads());
      assertEquals(0, config.activeRecoveryReads());
      config.assertDurableUnchanged();
      owners.assertOwnerQuotaAvailable();
      ApprovalConfigMysqlSimulationT1Test.assertNoMarker();
    }
  }

  @Test void changedBytesInLegalNewBootWindowAreRejectedAndT1FailsClosed() {
    try (var owners = new ConfigLocalReadFixture(false, true); var config = new ConfigSimulationT1Fixture()) {
      var oldGate = config.gate();
      config.failAfterCommittedCas();
      assertUnavailableThroughT1(oldGate, owners);
      assertEquals(0, config.activeReads());

      config.retireAndStartRecovery();
      config.rejectChangedRecovery();
      assertInstanceOf(ApprovalConfigPublicationGate.Unavailable.class, oldGate.open(TENANT));
      assertUnavailableThroughT1(config.recoveryGate(), owners);
      assertEquals(0, config.activeReads());
      assertEquals(0, config.activeRecoveryReads());
      assertEquals(0, owners.ownerCaptures());
      assertEquals(0, owners.ownerFinishes());
      config.assertDurableUnchanged();
      owners.assertOwnerQuotaAvailable();
      ApprovalConfigMysqlSimulationT1Test.assertNoMarker();
    }
  }

  private void assertUnavailableThroughT1(ApprovalConfigPublicationGate gate, ConfigLocalReadFixture owners) {
    assertInstanceOf(ApprovalConfigPublicationGate.Unavailable.class, gate.open(TENANT));
    var result = t1.commit(t1.source(), t1.coordinator(gate, owners.bridge(true)));
    ApprovalConfigMysqlSimulationT1Test.assertClosed(result, LegacyApprovalT1Coordinator.Status.PREPARE_FAILED);
  }
}
