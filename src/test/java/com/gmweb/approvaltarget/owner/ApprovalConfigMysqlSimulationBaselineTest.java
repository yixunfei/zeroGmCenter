package com.gmweb.approvaltarget.owner;

import com.gmweb.approvaltarget.owner.ApprovalConfigRecoveryAuthority.Boot;
import com.gmweb.approvaltarget.owner.ApprovalConfigRecoveryAuthority.Durable;
import com.gmweb.approvaltarget.owner.ApprovalConfigRecoveryAuthority.Issued;
import com.gmweb.approvaltarget.owner.ApprovalConfigRecoveryAuthority.Pause;
import com.gmweb.approvaltarget.owner.ApprovalOwnerSnapshot.ConfigPayload;
import com.gmweb.approvaltarget.owner.ApprovalOwnerSnapshotSpi.ConfigMark;
import com.gmweb.approvaltarget.owner.ApprovalOwnerSnapshotSpi.Mark;
import java.sql.SQLException;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import static com.gmweb.approvaltarget.owner.ApprovalConfigRecoveryAuthority.*;
import static org.junit.jupiter.api.Assertions.*;

/** Real Store and MySQL; identity, lease, time, retirement and admission remain test-only simulations. */
@org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable(named = "GM_CONFIG_SIMULATION", matches = ".+")
class ApprovalConfigMysqlSimulationBaselineTest {
  private static final class Fixture implements AutoCloseable {
    final ConfigSimulationJdbc db = new ConfigSimulationJdbc(ConfigSimulationJdbc.Settings.fromEnvironment());
    final ApprovalConfigRecoveryAuthority authority;
    Fixture() { db.createEmpty(); authority = new ApprovalConfigRecoveryAuthority(db); }
    @Override public void close() {
      try { authority.close(); }
      finally {
        try { db.close(); }
        finally { assertEquals(db.opened.get(), db.closed.get(), "every owned JDBC connection must close"); }
      }
    }
  }

  private static void unavailable(Runnable action) {
    assertEquals("OWNER_UNAVAILABLE", assertThrows(OwnerSnapshotException.class, action::run).getMessage());
  }
  private static void noRead(Boot boot) {
    unavailable(() -> { try (var read = boot.read()) { read.finishRead(); } });
  }
  private static void readable(Boot boot) {
    try (var read = boot.read()) { assertNotNull(read.configValues()); read.finishRead(); }
  }

  @Test void bootstrapRenewalAndSimulatedNewBootPersistTheSameFullState() {
    try (var f = new Fixture()) {
      assertInstanceOf(ApprovalConfigPublicationGate.Unavailable.class, new ApprovalConfigPublicationGate().open(42));
      Boot a = f.authority.start(); Issued first = f.authority.issue(a, a.begin(), 60);
      f.authority.publish(a, first); readable(a);
      long bootstrapConnection = f.db.connectionId("cas");
      Durable initial = f.db.readFresh(); long independentRead = f.db.connectionId("verify");
      assertNotEquals(bootstrapConnection, independentRead);
      assertEquals(mark(first.root), initial.mark());
      assertArrayEquals(first.root.configPayload().bytesCopy(), initial.bytes().bytesCopy());
      assertEquals(Map.of(42L, 1L, 99L, 7L), initial.floors());
      assertEquals("history-1", initial.history()); assertEquals(1, initial.version());
      try (var earlierRead = a.read()) {
        Issued renewal = f.authority.issueCurrent(a, a.begin(), 80);
        f.authority.publish(a, renewal); earlierRead.finishRead(); readable(a);
      }
      assertEquals(initial, f.db.readFresh()); assertEquals(1, f.db.updates.get());
      f.authority.retire(a); f.authority.ackAll(a);
      Boot b = f.authority.start(); Issued recovery = f.authority.issueCurrent(b, b.begin(), 100);
      f.authority.publish(b, recovery); readable(b);
      assertEquals(initial, f.db.readFresh()); assertEquals(1, f.db.updates.get());
      System.out.printf("bootstrap casConnection=%d freshReadConnection=%d v=%d removedFloor99=%d renewalAndBoot=confirmed%n",
          bootstrapConnection, independentRead, initial.version(), initial.floors().get(99L));
    }
  }

  enum Race { VERSION, FLOORS, HISTORY, BYTES, ADVANCE }

  @ParameterizedTest(name = "independent committed change: {0}")
  @EnumSource(Race.class)
  void changedFullStateRejectsPreviouslyAuthenticatedCas(Race race) throws Exception {
    try (var f = new Fixture()) {
      Boot a = f.authority.start(); f.authority.publish(a, f.authority.issue(a, a.begin(), 100));
      Durable initial = f.db.readFresh();
      f.authority.retire(a); f.authority.ackAll(a);
      Boot b = f.authority.start(); Issued candidate = f.authority.issueCurrent(b, b.begin(), 120);
      Pause pause = new Pause(); b.adapter.beforeCas = pause;
      ExecutorService executor = Executors.newSingleThreadExecutor();
      try {
        Future<?> oldAttempt = executor.submit(() -> unavailable(() -> f.authority.publish(b, candidate)));
        assertTrue(pause.entered(), "load and authentication must reach the pre-CAS gate");
        assertEquals(1, b.adapter.authCalls);
        long loadConnection = f.db.connectionId("load");
        Durable advanced = change(initial, race);
        assertNotEquals(initial, advanced);
        f.db.compete(initial, advanced); // commit on a different connection before releasing old CAS
        long competitorConnection = f.db.connectionId("competitor");
        pause.release(); oldAttempt.get(10, TimeUnit.SECONDS);
        long casConnection = f.db.connectionId("cas");
        assertTrue(loadConnection > 0 && competitorConnection > 0 && casConnection > 0);
        assertNotEquals(loadConnection, competitorConnection);
        assertNotEquals(loadConnection, casConnection);
        assertNotEquals(competitorConnection, casConnection);
        assertEquals(1, b.adapter.casCalls); assertEquals(0, b.adapter.commits);
        noRead(b); assertEquals(advanced, f.db.readFresh());
        assertTrue(advanced.floors().get(99L) >= initial.floors().get(99L));
        System.out.printf("race=%s load=%d competingCommit=%d staleCas=%d rejected=true v=%d removedFloor99=%d%n",
            race, loadConnection, competitorConnection, casConnection, advanced.version(), advanced.floors().get(99L));
      } finally {
        pause.release(); executor.shutdownNow();
        assertTrue(executor.awaitTermination(10, TimeUnit.SECONDS), "worker must terminate");
      }
    }
  }

  private static Durable change(Durable initial, Race race) {
    return switch (race) {
      case VERSION -> new Durable(initial.mark(), initial.bytes(), initial.floors(), initial.history(), initial.version() + 1);
      case FLOORS -> new Durable(initial.mark(), initial.bytes(), Map.of(42L, 2L, 99L, 8L), initial.history(), initial.version());
      case HISTORY -> new Durable(initial.mark(), initial.bytes(), initial.floors(), "history-advanced", initial.version());
      case BYTES -> new Durable(initial.mark(), ConfigPayload.boundedCopy(payload(true)), initial.floors(), initial.history(), initial.version());
      case ADVANCE -> new Durable(new Mark("source", "epoch", 2, "d2", Map.of(42L, "scope-42")),
          ConfigPayload.boundedCopy(payload(true)), Map.of(42L, 2L, 99L, 8L), "history-2", initial.version() + 1);
    };
  }

  @Test void sameMarkDifferentBytesAndStalePermitCannotWrite() {
    try (var f = new Fixture()) {
      Boot a = f.authority.start(); f.authority.publish(a, f.authority.issue(a, a.begin(), 100));
      Durable initial = f.db.readFresh(); f.authority.retire(a); f.authority.ackAll(a);
      Boot b = f.authority.start(); Issued changed = f.authority.issue(b, b.begin(), 120, payload(true));
      assertEquals(initial.mark(), mark(changed.root)); assertNotEquals(initial.bytes(), changed.root.configPayload());
      int before = f.db.casTransactions.get();
      unavailable(() -> f.authority.publish(b, changed)); noRead(b);
      assertEquals(before, f.db.casTransactions.get()); assertEquals(initial, f.db.readFresh());
      assertEquals(1, f.db.updates.get());
    }
  }

  @Test void casWithoutPermitOrAfterChallengeReplacementCannotCommit() {
    try (var f = new Fixture()) {
      Boot a = f.authority.start(); Issued candidate = f.authority.issue(a, a.begin(), 100);
      ConfigMark next = new ConfigMark(mark(candidate.root), candidate.root.configPayload());
      assertFalse(a.adapter.compareAndAdvanceConfig(null, next));
      ConfigMark loaded = a.adapter.loadConfig();
      a.adapter.authenticate(candidate.cycle, candidate.root, candidate.proof, null, loaded);
      a.begin(); // current object changed after authentication
      assertFalse(a.adapter.compareAndAdvanceConfig(loaded, next));
      Issued current = f.authority.issue(a, a.begin(), 110);
      ConfigMark currentBaseline = a.adapter.loadConfig();
      a.adapter.authenticate(current.cycle, current.root, current.proof, null, currentBaseline);
      ConfigMark differentBytes = new ConfigMark(mark(current.root), ConfigPayload.boundedCopy(payload(true)));
      assertFalse(a.adapter.compareAndAdvanceConfig(currentBaseline, differentBytes));
      assertFalse(a.adapter.compareAndAdvanceConfig(currentBaseline,
          new ConfigMark(mark(current.root), current.root.configPayload()))); // consumed permit cannot be reused
      assertEquals(0, f.db.casTransactions.get()); assertEquals(0, f.db.updates.get());
      assertEquals(ConfigSimulationJdbc.empty(), f.db.readFresh()); noRead(a);
    }
  }

  @Test void failureAfterDatabaseUpdateRollsBackAndCannotInstall() {
    try (var f = new Fixture()) {
      f.db.failAfterUpdate = true;
      Boot a = f.authority.start(); Issued issue = f.authority.issue(a, a.begin(), 100);
      unavailable(() -> f.authority.publish(a, issue)); noRead(a);
      assertEquals(1, f.db.updates.get()); assertEquals(1, f.db.rollbacks.get());
      assertEquals(ConfigSimulationJdbc.empty(), f.db.readFresh());
      System.out.println("injected after-update failure: rollback confirmed and fresh connection read empty slot");
    }
  }

  @Test void simulationAccountCannotReadBusinessSchema() throws Exception {
    var settings = ConfigSimulationJdbc.Settings.fromEnvironment();
    try (var c = settings.connect(); var s = c.createStatement()) {
      SQLException denied = assertThrows(SQLException.class, () -> s.executeQuery("SELECT 1 FROM gmweb_sandbox.tenants WHERE 1=0"));
      assertEquals(1142, denied.getErrorCode());
      System.out.println("simulation account cross-schema SELECT denied by MySQL error 1142");
    }
  }
}
