package com.gmweb.routing.cache;

import static com.gmweb.routing.cache.PreviewCacheCoordinatorFixtures.TENANT;
import static com.gmweb.routing.cache.PreviewCacheCoordinatorFixtures.key;
import static org.assertj.core.api.Assertions.assertThat;

import com.gmweb.routing.cache.PreviewCacheCoordinator.AwaitKind;
import com.gmweb.routing.cache.PreviewCacheCoordinator.AwaitOutcome;
import com.gmweb.routing.cache.PreviewCacheCoordinator.CommitOutcome;
import com.gmweb.routing.cache.PreviewCacheCoordinator.LocalPhase;
import com.gmweb.routing.cache.PreviewCacheCoordinator.Registration;
import com.gmweb.routing.cache.PreviewCacheCoordinator.Settings;
import com.gmweb.routing.cache.PreviewCacheCoordinator.Slot;
import com.gmweb.routing.cache.PreviewCacheCoordinatorFixtures.BlockingGate;
import com.gmweb.routing.cache.PreviewCacheCoordinatorFixtures.GatedHooks;
import com.gmweb.routing.cache.PreviewCacheCoordinatorFixtures.MutableClock;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

/**
 * Task-card group (e): the three R9 §5.3.4 timings, made deterministic with the gated seam
 * — never a bare await=false judged as timeout. T1: cancellation fixed but countDown
 * delayed, await=false still reports cancellation. T2: no cancellation, await=false fixes
 * TIMED_OUT under the lock; late cancel/commit never revive. T3: await already returned
 * false but the adjudication lock not yet taken; a cancel that takes the lock first wins.
 */
class PreviewCacheCoordinatorAwaitAdjudicationTest {

  private static final long T0 = 1_000_000L;
  private static final long SHORT_WAIT_MS = 100L;

  private static Registration leader(PreviewCacheCoordinator coordinator, PreviewCacheKey key) {
    Registration registration = coordinator.registerOrJoin(TENANT, key);
    assertThat(registration.role()).isEqualTo(PreviewCacheCoordinator.Role.LEADER);
    return registration;
  }

  /** T1: CANCELLED is set under the lock, the wake-up countDown is gated; await=false still reports CANCELLED. */
  @Test
  void cancelSetButCountDownDelayedFalseAwaitStillReportsCancel() throws Exception {
    BlockingGate gate = new BlockingGate();
    PreviewCacheCoordinator coordinator = new PreviewCacheCoordinator(
        Settings.defaults(), new MutableClock(T0), GatedHooks.onWakeup(gate));
    Slot slot = leader(coordinator, key("t1")).slot();
    Registration waiter = coordinator.registerOrJoin(TENANT, slot.key());
    AtomicReference<Throwable> cancelError = new AtomicReference<>();
    CountDownLatch cancelDone = new CountDownLatch(1);
    Thread canceller = new Thread(() -> {
      try {
        assertThat(coordinator.cancelWaiter(slot, waiter.token())).isTrue(); // sets CANCELLED, then blocks pre-countDown
      } catch (Throwable error) {
        cancelError.set(error);
      } finally {
        cancelDone.countDown();
      }
    });
    canceller.start();
    try {
      gate.awaitEntered(); // CANCELLED is visible under the lock; the latch is still 1

      AwaitOutcome decision = coordinator.awaitDecision(slot, waiter.token(), SHORT_WAIT_MS);
      assertThat(decision.kind()).isEqualTo(AwaitKind.CANCELLED); // false wake, still cancellation — never timeout
      assertThat(waiter.token().phase()).isEqualTo(LocalPhase.CANCELLED);
    } finally {
      gate.open(); // late countDown must not change the chosen reason
      assertThat(cancelDone.await(10, TimeUnit.SECONDS)).isTrue();
      canceller.join(10_000L);
      coordinator.releaseWaiter(slot, waiter.token());
      coordinator.finallyRelease(slot);
    }
    assertThat(cancelError.get()).isNull();
    assertThat(waiter.token().phase()).isEqualTo(LocalPhase.CANCELLED);
  }

  /** T2: no cancellation; await=false fixes TIMED_OUT under the lock; late cancel/commit never revive. */
  @Test
  void falseAwaitFixesTimedOutAndLateSignalsDoNotRevive() {
    PreviewCacheCoordinator coordinator =
        new PreviewCacheCoordinator(Settings.defaults(), new MutableClock(T0));
    Slot slot = leader(coordinator, key("t2")).slot();
    Registration waiter = coordinator.registerOrJoin(TENANT, slot.key());
    try {
      AwaitOutcome decision = coordinator.awaitDecision(slot, waiter.token(), SHORT_WAIT_MS);
      assertThat(decision.kind()).isEqualTo(AwaitKind.TIMED_OUT); // fixed under the lock, Slot never read
      assertThat(waiter.token().phase()).isEqualTo(LocalPhase.TIMED_OUT);

      assertThat(coordinator.cancelWaiter(slot, waiter.token())).isFalse(); // late cancel has no effect
      assertThat(waiter.token().phase()).isEqualTo(LocalPhase.TIMED_OUT);
      assertThat(coordinator.commitDelivery(slot, waiter.token()))
          .isEqualTo(CommitOutcome.REJECTED_TIMED_OUT); // commit never revives a timeout

      waiter.token().done().countDown(); // a stray late notification is inert
      AwaitOutcome repeated = coordinator.awaitDecision(slot, waiter.token(), SHORT_WAIT_MS);
      assertThat(repeated.kind()).isEqualTo(AwaitKind.TIMED_OUT); // stays timed out
    } finally {
      coordinator.releaseWaiter(slot, waiter.token());
      coordinator.finallyRelease(slot);
    }
    assertThat(coordinator.cancelWaiter(slot, waiter.token())).isFalse(); // released: still nothing
    assertThat(coordinator.commitDelivery(slot, waiter.token())).isEqualTo(CommitOutcome.TOKEN_RELEASED);
  }

  /** T3: await returned false but the adjudication lock is gated; a cancel taking the lock first wins. */
  @Test
  void falseReturnedButLockNotTakenCancelWinsAdjudication() throws Exception {
    BlockingGate gate = new BlockingGate();
    PreviewCacheCoordinator coordinator = new PreviewCacheCoordinator(
        Settings.defaults(), new MutableClock(T0), GatedHooks.onAdjudication(gate));
    Slot slot = leader(coordinator, key("t3")).slot();
    Registration waiter = coordinator.registerOrJoin(TENANT, slot.key());
    AtomicReference<AwaitOutcome> outcome = new AtomicReference<>();
    AtomicReference<Throwable> waiterError = new AtomicReference<>();
    Thread waiting = new Thread(() -> {
      try {
        // latch times out (false), then the thread blocks BEFORE taking the metaLock
        outcome.set(coordinator.awaitDecision(slot, waiter.token(), SHORT_WAIT_MS));
      } catch (Throwable error) {
        waiterError.set(error);
      }
    });
    waiting.start();
    try {
      gate.awaitEntered(); // await=false already returned; the adjudication lock is not yet taken

      assertThat(coordinator.cancelWaiter(slot, waiter.token())).isTrue(); // cancel takes the lock first
    } finally {
      gate.open();
      waiting.join(10_000L);
      coordinator.releaseWaiter(slot, waiter.token());
      coordinator.finallyRelease(slot);
    }
    assertThat(waiterError.get()).isNull();
    assertThat(outcome.get()).isNotNull();
    assertThat(outcome.get().kind()).isEqualTo(AwaitKind.CANCELLED); // false must not pre-commit to timeout
    assertThat(waiter.token().phase()).isEqualTo(LocalPhase.CANCELLED);
  }
}
