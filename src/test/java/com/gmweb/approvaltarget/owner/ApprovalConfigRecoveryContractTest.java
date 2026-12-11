package com.gmweb.approvaltarget.owner;

import com.gmweb.approvaltarget.owner.ApprovalConfigRecoveryAuthority.Boot;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import static com.gmweb.approvaltarget.owner.ApprovalConfigRecoveryAuthority.*;
import static com.gmweb.approvaltarget.owner.ApprovalOwnerSnapshot.Kind.CONFIG;
import static org.junit.jupiter.api.Assertions.*;

/** Exercises the real Store through an isolated, deliberately non-production authority model. */
class ApprovalConfigRecoveryContractTest {
  private static void unavailable(Runnable action) {
    assertEquals("OWNER_UNAVAILABLE", assertThrows(OwnerSnapshotException.class, action::run).getMessage());
  }
  private static void noRead(Boot boot) {
    unavailable(() -> { try (var ignored = boot.read()) { /* always release unexpected success */ } });
  }
  private static void readable(Boot boot) {
    try (var read = boot.read()) { assertNotNull(read.configValues()); read.finishRead(); }
  }
  private static void shutdown(ExecutorService pool) throws InterruptedException {
    pool.shutdownNow(); assertTrue(pool.awaitTermination(10, TimeUnit.SECONDS));
  }

  @Test void activeRenewalAndSameNonceStaleReplayPreserveTheSuccessor() {
    try (var authority = new ApprovalConfigRecoveryAuthority()) {
      assertInstanceOf(ApprovalConfigPublicationGate.Unavailable.class, new ApprovalConfigPublicationGate().open(42));
      Boot a = authority.start(); a.repeatNonce = true;
      Issued first = authority.issue(a, a.begin(), 50); authority.publish(a, first);
      Durable initial = authority.durable();
      try (var originalRead = a.read()) {
        Issued renewal = authority.issue(a, a.begin(), 70); authority.publish(a, renewal);
        originalRead.finishRead();
        Issued stale = authority.issue(a, a.begin(), 80);
        Issued current = authority.issue(a, a.begin(), 90);
        assertEquals(stale.cycle.nonce(), current.cycle.nonce()); assertNotSame(stale.cycle, current.cycle);
        int auth = a.adapter.authCalls, cas = a.adapter.casCalls;
        a.store.abortAuthentication(stale.cycle);
        unavailable(() -> authority.publishAs(a, stale.cycle, stale.root, stale.proof));
        assertEquals(auth, a.adapter.authCalls); assertEquals(cas, a.adapter.casCalls);
        readable(a); authority.publish(a, current); a.store.abortAuthentication(stale.cycle); readable(a);
        assertEquals(4, authority.issuedCount()); assertFalse(authority.ended(stale));
      }
      assertEquals(initial, authority.durable());
      authority.retire(a); authority.ackAll(a);
      Boot b = authority.start(); Issued recovery = authority.issueCurrent(b, b.begin(), 100);
      authority.publish(b, recovery); readable(b); assertEquals(initial, authority.durable());
    }
  }

  @Test void invalidatedBootWithNewNonceCannotIssueOrAuthenticateAndRetirementIsSeparate() {
    try (var authority = new ApprovalConfigRecoveryAuthority()) {
      Boot a = authority.start(); Issued old = authority.issue(a, a.begin(), 80); authority.publish(a, old);
      Durable baseline = authority.durable(); authority.fence(a);
      var replacement = a.begin(); assertNotEquals(old.cycle.nonce(), replacement.nonce());
      assertThrows(IllegalStateException.class, () -> authority.issue(a, replacement, 90));
      int auth = a.adapter.authCalls, cas = a.adapter.casCalls;
      unavailable(() -> authority.publishAs(a, replacement, old.root, old.proof));
      assertEquals(auth + 1, a.adapter.authCalls); assertEquals(cas, a.adapter.casCalls); noRead(a);
      assertTrue(authority.acknowledge(old, authority.ackFor(old)));
      Boot b = authority.start(); Issued blocked = authority.issue(b, b.begin(), 100);
      unavailable(() -> authority.publish(b, blocked)); noRead(b); // ACK is not retirement
      authority.retire(b); authority.ackAll(b);
      authority.retire(a);
      Boot c = authority.start(); Issued allowed = authority.issueCurrent(c, c.begin(), 110);
      authority.publish(c, allowed); readable(c); assertEquals(baseline, authority.durable());
    }
  }

  @Test void expiredActiveBootCannotIssueBeforeRetirement() {
    try (var authority = new ApprovalConfigRecoveryAuthority()) {
      Boot a = authority.start(); Issued first = authority.issue(a, a.begin(), 40); authority.publish(a, first);
      Durable baseline = authority.durable();
      try (var currentRead = a.read()) {
        assertNotNull(currentRead.configValues());
        authority.setTime(40);
        unavailable(currentRead::finishRead); noRead(a);
        var next = a.begin(); assertNotEquals(first.cycle.nonce(), next.nonce());
        int count = authority.issuedCount();
        assertThrows(IllegalStateException.class, () -> authority.issue(a, next, 100));
        assertEquals(count, authority.issuedCount()); assertEquals(baseline, authority.durable());
      }
      assertTrue(authority.ended(first));
      Boot b = authority.start(); Issued blocked = authority.issueCurrent(b, b.begin(), 100);
      unavailable(() -> authority.publish(b, blocked)); noRead(b); // expiry does not prove retirement
      authority.retire(b); authority.ackAll(b); authority.retire(a);
      Boot c = authority.start(); Issued recovery = authority.issueCurrent(c, c.begin(), 120);
      authority.publish(c, recovery); readable(c); assertEquals(baseline, authority.durable());
    }
  }

  @Test void expiredReplacedReadKeepsActiveRenewalAndAllowsAnotherRenewal() {
    try (var authority = new ApprovalConfigRecoveryAuthority()) {
      Boot a = authority.start(); Issued first = authority.issue(a, a.begin(), 40); authority.publish(a, first);
      Durable baseline = authority.durable();
      try (var oldRead = a.read()) {
        Issued renewal = authority.issue(a, a.begin(), 80); authority.publish(a, renewal);
        authority.setTime(40); unavailable(oldRead::finishRead);
        assertTrue(authority.ended(first)); assertFalse(authority.ended(renewal)); readable(a);
        Issued next = authority.issue(a, a.begin(), 100); authority.publish(a, next); readable(a);
        assertEquals(3, authority.issuedCount()); assertEquals(baseline, authority.durable());
      }
      authority.retire(a); authority.ackAll(a);
      Boot b = authority.start(); Issued recovery = authority.issueCurrent(b, b.begin(), 120);
      authority.publish(b, recovery); readable(b); assertEquals(baseline, authority.durable());
    }
  }

  @Test void completeInventoryNeedsExactLastAckOrTrustedExpiryIncludingFailedAttempts() {
    for (boolean expireLast : new boolean[] {false, true}) {
      try (var authority = new ApprovalConfigRecoveryAuthority()) {
        Boot a = authority.start(); Issued first = authority.issue(a, a.begin(), 30); authority.publish(a, first);
        Issued uninstalled = authority.issue(a, a.begin(), 50);
        Issued overlap = authority.issue(a, a.begin(), 70); authority.publish(a, overlap);
        Issued failed = authority.issue(a, a.begin(), 80);
        unavailable(() -> authority.publishAs(a, failed.cycle, failed.root, overlap.proof));
        Durable baseline = authority.durable();
        authority.disconnect(a); authority.retire(a);
        assertEquals(4, authority.issuedCount()); assertFalse(authority.ended(failed));
        for (Issued entry : new Issued[] {first, uninstalled, overlap})
          assertTrue(authority.acknowledge(entry, authority.ackFor(entry)));
        assertFalse(authority.acknowledge(failed, authority.ackFor(uninstalled)));
        authority.unknownSourceTime();
        Boot b = authority.start(); Issued blocked = authority.issue(b, b.begin(), 200);
        unavailable(() -> authority.publish(b, blocked)); noRead(b);
        assertEquals(baseline, authority.durable()); assertFalse(authority.ended(failed));
        authority.retire(b); authority.ackAll(b); // failed recovery has its own issued lease
        if (expireLast) authority.setTime(80);
        else assertTrue(authority.acknowledge(failed, authority.ackFor(failed)));
        assertTrue(authority.ended(failed)); assertTrue(authority.ended(blocked));
        Boot c = authority.start(); Issued allowed = authority.issueCurrent(c, c.begin(), 220);
        authority.publish(c, allowed); readable(c); assertEquals(baseline, authority.durable());
      }
    }
  }

  @Test void sameMarkDifferentCompleteBytesAndBorrowedProofAreRejected() {
    try (var authority = new ApprovalConfigRecoveryAuthority()) {
      Boot a = authority.start(); Issued first = authority.issue(a, a.begin(), 100); authority.publish(a, first);
      Durable baseline = authority.durable(); authority.retire(a); authority.ackAll(a);
      Boot b = authority.start(); Issued changed = authority.issue(b, b.begin(), 120, payload(true));
      assertEquals(baseline.mark(), mark(changed.root));
      assertNotEquals(baseline.bytes(), changed.root.configPayload());
      unavailable(() -> authority.publish(b, changed)); noRead(b);
      assertEquals(0, b.adapter.casCalls); assertEquals(baseline, authority.durable());
      var afterFailure = b.begin(); assertNotEquals(changed.cycle.nonce(), afterFailure.nonce());
      assertThrows(IllegalStateException.class, () -> authority.issue(b, afterFailure, 125));
      unavailable(() -> authority.publishAs(b, afterFailure, changed.root, changed.proof)); noRead(b);
      authority.retire(b); authority.ackAll(b);
      Boot c = authority.start(); Issued correct = authority.issueCurrent(c, c.begin(), 130);
      unavailable(() -> authority.publishAs(c, correct.cycle, correct.root, changed.proof));
      noRead(c); assertEquals(baseline, authority.durable());
      authority.retire(c); authority.ackAll(c);
      Boot d = authority.start(); Issued allowed = authority.issueCurrent(d, d.begin(), 140);
      authority.publish(d, allowed); readable(d); assertEquals(baseline, authority.durable());
    }
  }

  @Test void currentCycleCannotUseAnotherIssuedCandidatesAuthentication() {
    try (var authority = new ApprovalConfigRecoveryAuthority()) {
      Boot a = authority.start(); a.repeatNonce = true;
      authority.publish(a, authority.issue(a, a.begin(), 100));
      Issued stale = authority.issue(a, a.begin(), 110);
      Issued current = authority.issue(a, a.begin(), 120);
      assertEquals(stale.cycle.nonce(), current.cycle.nonce());
      Durable baseline = authority.durable(); int auth = a.adapter.authCalls, cas = a.adapter.casCalls;
      unavailable(() -> authority.publishAs(a, current.cycle, stale.root, stale.proof));
      assertEquals(auth + 1, a.adapter.authCalls); assertEquals(cas, a.adapter.casCalls); noRead(a);
      assertFalse(authority.ended(stale)); assertFalse(authority.ended(current));
      authority.retire(a); authority.ackAll(a);
      Boot b = authority.start(); Issued recovery = authority.issueCurrent(b, b.begin(), 130);
      authority.publish(b, recovery); readable(b); assertEquals(baseline, authority.durable());
    }
  }

  @Test void hiddenBaselineChangeDuringCasIsNotOverwritten() throws Exception {
    for (int component = 0; component < 3; component++) {
      try (var authority = new ApprovalConfigRecoveryAuthority()) {
        Boot a = authority.start(); authority.publish(a, authority.issue(a, a.begin(), 100));
        Durable baseline = authority.durable(); authority.retire(a); authority.ackAll(a);
        Boot b = authority.start(); Issued candidate = authority.issueCurrent(b, b.begin(), 120);
        Pause pause = new Pause(); b.adapter.beforeCas = pause;
        ExecutorService pool = Executors.newSingleThreadExecutor();
        try {
          Future<?> pending = pool.submit(() -> unavailable(() -> authority.publish(b, candidate)));
          assertTrue(pause.entered()); authority.changeHiddenBaseline(component);
          Durable changed = authority.durable();
          assertEquals(baseline.mark(), changed.mark()); assertEquals(baseline.bytes(), changed.bytes());
          if (component == 0) assertEquals(baseline.version() + 1, changed.version());
          if (component == 1) assertNotEquals(baseline.floors(), changed.floors());
          if (component == 2) assertNotEquals(baseline.history(), changed.history());
          pause.release(); pending.get(10, TimeUnit.SECONDS);
          assertEquals(0, b.adapter.commits); assertEquals(changed, authority.durable()); noRead(b);
          authority.retire(b); authority.ackAll(b);
          Boot c = authority.start(); Issued retried = authority.issueCurrent(c, c.begin(), 140);
          authority.publish(c, retried); readable(c); assertEquals(changed, authority.durable());
        } finally { pause.release(); shutdown(pool); }
      }
    }
  }

  @Test void competingAdvanceBeforeCasPreservesNewBytesAndRemovedTenantFloor() throws Exception {
    try (var authority = new ApprovalConfigRecoveryAuthority()) {
      Boot a = authority.start(); authority.publish(a, authority.issue(a, a.begin(), 100));
      Durable baseline = authority.durable(); authority.retire(a); authority.ackAll(a);
      Boot b = authority.start(); Issued candidate = authority.issueCurrent(b, b.begin(), 120);
      Pause pause = new Pause(); b.adapter.beforeCas = pause;
      ExecutorService pool = Executors.newSingleThreadExecutor();
      try {
        Future<?> pending = pool.submit(() -> unavailable(() -> authority.publish(b, candidate)));
        assertTrue(pause.entered());
        // Inject an ordering violation so a local fence cannot mask a missing durable CAS comparison.
        authority.forceCompetingAdvance(); Durable advanced = authority.durable();
        assertEquals(2, advanced.mark().generation()); assertNotEquals(baseline.bytes(), advanced.bytes());
        assertTrue(advanced.floors().get(99L) >= baseline.floors().get(99L));
        pause.release(); pending.get(10, TimeUnit.SECONDS);
        assertEquals(0, b.adapter.commits); assertEquals(advanced, authority.durable()); noRead(b);
        authority.retire(b); authority.ackAll(b);
        Boot c = authority.start(); Issued recovery = authority.issueCurrent(c, c.begin(), 140);
        authority.publish(c, recovery); readable(c); assertEquals(advanced, authority.durable());
      } finally { pause.release(); shutdown(pool); }
    }
  }

  @Test void successfulCasBeforeInstallSurvivesFenceOrResponseFailure() throws Exception {
    for (boolean failResponse : new boolean[] {false, true}) {
      try (var authority = new ApprovalConfigRecoveryAuthority()) {
        Boot a = authority.start(); Issued candidate = authority.issue(a, a.begin(), 100);
        Pause pause = new Pause(); a.adapter.afterCas = pause; a.adapter.throwAfterCas = failResponse;
        ExecutorService pool = Executors.newSingleThreadExecutor();
        try {
          Future<?> pending = pool.submit(() -> unavailable(() -> authority.publish(a, candidate)));
          assertTrue(pause.entered()); Durable committed = authority.durable();
          assertEquals(1, a.adapter.commits); assertNotNull(committed.mark());
          Durable expected = committed;
          if (!failResponse) {
            authority.retire(a); authority.ackAll(a); authority.advanceExternal();
            expected = authority.durable(); assertEquals(2, expected.mark().generation());
          }
          pause.release(); pending.get(10, TimeUnit.SECONDS);
          assertEquals(expected, authority.durable()); noRead(a);
          if (failResponse) {
            assertFalse(authority.ended(candidate)); authority.retire(a); authority.ackAll(a);
          } else assertTrue(authority.ended(candidate));
          Boot b = authority.start(); Issued recovery = authority.issueCurrent(b, b.begin(), 120);
          authority.publish(b, recovery); readable(b); assertEquals(expected, authority.durable());
        } finally { pause.release(); shutdown(pool); }
      }
    }
  }

  @Test void staleCasFailureOnlyCleansItsOwnCycle() throws Exception {
    try (var authority = new ApprovalConfigRecoveryAuthority()) {
      Boot a = authority.start(); a.repeatNonce = true;
      authority.publish(a, authority.issue(a, a.begin(), 100)); Durable baseline = authority.durable();
      Issued stale = authority.issue(a, a.begin(), 110);
      Pause pause = new Pause(); a.adapter.beforeCas = pause;
      ExecutorService pool = Executors.newSingleThreadExecutor();
      try {
        Future<?> pending = pool.submit(() -> unavailable(() -> authority.publish(a, stale)));
        assertTrue(pause.entered()); Issued successor = authority.issue(a, a.begin(), 120);
        assertEquals(stale.cycle.nonce(), successor.cycle.nonce()); a.store.abortAuthentication(stale.cycle);
        readable(a); pause.release(); pending.get(10, TimeUnit.SECONDS);
        assertFalse(authority.ended(stale)); a.adapter.beforeCas = null;
        authority.publish(a, successor); readable(a); assertEquals(baseline, authority.durable());
        authority.retire(a); authority.ackAll(a); assertTrue(authority.ended(stale));
      } finally { pause.release(); shutdown(pool); }
    }
  }

  @Test void capturedReadCannotFinishAfterFenceOrExpiryButFinishedReadStaysFinished() throws Exception {
    for (boolean expire : new boolean[] {false, true}) {
      try (var authority = new ApprovalConfigRecoveryAuthority()) {
        Boot a = authority.start(); Issued candidate = authority.issue(a, a.begin(), 40); authority.publish(a, candidate);
        Durable baseline = authority.durable(); Pause pause = new Pause();
        ExecutorService pool = Executors.newSingleThreadExecutor();
        try (var finished = a.read(); var staged = a.read()) {
          assertNotNull(finished.configValues()); finished.finishRead(); assertNotNull(staged.configValues());
          Future<?> pending = pool.submit(() -> { pause.stop(); unavailable(staged::finishRead); });
          assertTrue(pause.entered());
          if (expire) authority.setTime(40); else authority.fence(a);
          pause.release(); pending.get(10, TimeUnit.SECONDS);
          finished.finishRead(); noRead(a); assertEquals(baseline, authority.durable());
          staged.close(); unavailable(staged::configValues);
          authority.retire(a); authority.ackAll(a); assertTrue(authority.ended(candidate));
        } finally { pause.release(); shutdown(pool); }
      }
    }
  }
}
