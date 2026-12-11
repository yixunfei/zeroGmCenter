package com.gmweb.routing.cache;

import static com.gmweb.routing.cache.PreviewCacheCoordinatorFixtures.TENANT;
import static com.gmweb.routing.cache.PreviewCacheCoordinatorFixtures.key;
import static com.gmweb.routing.cache.PreviewCacheCoordinatorFixtures.storeablePublication;
import static org.assertj.core.api.Assertions.assertThat;

import com.gmweb.routing.cache.PreviewCacheCoordinator.AwaitKind;
import com.gmweb.routing.cache.PreviewCacheCoordinator.AwaitOutcome;
import com.gmweb.routing.cache.PreviewCacheCoordinator.CommitOutcome;
import com.gmweb.routing.cache.PreviewCacheCoordinator.LocalPhase;
import com.gmweb.routing.cache.PreviewCacheCoordinator.Registration;
import com.gmweb.routing.cache.PreviewCacheCoordinator.Role;
import com.gmweb.routing.cache.PreviewCacheCoordinator.Settings;
import com.gmweb.routing.cache.PreviewCacheCoordinator.Slot;
import com.gmweb.routing.cache.PreviewCacheCoordinator.SlotState;
import com.gmweb.routing.cache.PreviewCacheCoordinator.WaiterToken;
import com.gmweb.routing.cache.PreviewCacheCoordinatorFixtures.MutableClock;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Task-card group (f): interrupt restores the flag, the original failure cause keeps its
 * identity, all seven waiter exits release the token exactly once in finally (and waiter
 * release never touches activeSlots), the 33rd waiter joins normally after all 32 exit, and
 * late notifications/cancel/commit after release never revive the token.
 */
class PreviewCacheCoordinatorReleaseContractTest {

  private static final long T0 = 1_000_000L;

  private static PreviewCacheCoordinator coordinator() {
    return new PreviewCacheCoordinator(Settings.defaults(), new MutableClock(T0));
  }

  private static Slot leader(PreviewCacheCoordinator coordinator, String subject) {
    Registration registration = coordinator.registerOrJoin(TENANT, key(subject));
    assertThat(registration.role()).isEqualTo(Role.LEADER);
    return registration.slot();
  }

  private static WaiterToken join(PreviewCacheCoordinator coordinator, Slot slot) {
    Registration registration = coordinator.registerOrJoin(TENANT, slot.key());
    assertThat(registration.role()).isEqualTo(Role.WAITER);
    return registration.token();
  }

  /** InterruptedException: the interrupt flag is restored and the exit stays an interrupt, never a cancel. */
  @Test
  void interruptRestoresFlagAndKeepsInterruptSemantics() {
    PreviewCacheCoordinator coordinator = coordinator();
    Slot slot = leader(coordinator, "interrupt");
    WaiterToken token = join(coordinator, slot);
    try {
      Thread.currentThread().interrupt(); // latch await throws immediately
      AwaitOutcome decision = coordinator.awaitDecision(slot, token, 5_000L);
      assertThat(decision.kind()).isEqualTo(AwaitKind.INTERRUPTED);
      assertThat(Thread.currentThread().isInterrupted()).isTrue(); // flag restored, not swallowed
      assertThat(token.phase()).isEqualTo(LocalPhase.WAITING); // interrupt chose no local terminal phase
    } finally {
      Thread.interrupted(); // clear the test thread's flag for later latches
      coordinator.releaseWaiter(slot, token);
      coordinator.finallyRelease(slot);
    }
  }

  /** The leader's original failure cause reaches the waiter with its identity preserved. */
  @Test
  void originalFailureCauseIdentityIsPreserved() {
    PreviewCacheCoordinator coordinator = coordinator();
    Slot slot = leader(coordinator, "cause");
    WaiterToken token = join(coordinator, slot);
    RuntimeException original = new RuntimeException("source read failed");
    try {
      assertThat(coordinator.decideFailure(slot, original)).isTrue();
      AwaitOutcome decision = coordinator.awaitDecision(slot, token);
      assertThat(decision.kind()).isEqualTo(AwaitKind.FAILURE);
      assertThat(decision.cause()).isSameAs(original); // pass-through, never wrapped or rewritten
    } finally {
      coordinator.releaseWaiter(slot, token);
      coordinator.finallyRelease(slot);
    }
  }

  /**
   * All seven waiter exits — success, frame-B failure, source failure, invalidation,
   * timeout, interruption, cancellation — release the token exactly once; waiter release
   * never touches activeSlots and a repeated release is a no-op.
   */
  @Test
  void sevenExitsEachReleaseWaiterExactlyOnce() {
    PreviewCacheCoordinator coordinator = coordinator();
    int expectedActive = 0;

    // Exit 1: success (candidate committed)
    Slot slot = leader(coordinator, "exit-success");
    expectedActive++;
    WaiterToken token = join(coordinator, slot);
    coordinator.decideSuccess(slot, storeablePublication("exit-success"));
    assertThat(coordinator.awaitDecision(slot, token).kind()).isEqualTo(AwaitKind.SUCCESS_CANDIDATE);
    assertThat(coordinator.commitDelivery(slot, token)).isEqualTo(CommitOutcome.COMMITTED);
    releaseExactlyOnce(coordinator, slot, token, expectedActive);
    coordinator.finallyRelease(slot);
    expectedActive--;

    // Exit 2: frame-B failure (candidate seen, caller never commits)
    slot = leader(coordinator, "exit-b-failure");
    expectedActive++;
    token = join(coordinator, slot);
    coordinator.decideSuccess(slot, storeablePublication("exit-b-failure"));
    assertThat(coordinator.awaitDecision(slot, token).kind()).isEqualTo(AwaitKind.SUCCESS_CANDIDATE);
    assertThat(token.phase()).isEqualTo(LocalPhase.WAITING); // B failed: nothing committed
    releaseExactlyOnce(coordinator, slot, token, expectedActive);
    coordinator.finallyRelease(slot);
    expectedActive--;

    // Exit 3: source failure (original cause)
    slot = leader(coordinator, "exit-source-failure");
    expectedActive++;
    token = join(coordinator, slot);
    coordinator.decideFailure(slot, new RuntimeException("boom"));
    assertThat(coordinator.awaitDecision(slot, token).kind()).isEqualTo(AwaitKind.FAILURE);
    releaseExactlyOnce(coordinator, slot, token, expectedActive);
    coordinator.finallyRelease(slot);
    expectedActive--;

    // Exit 4: invalidation
    slot = leader(coordinator, "exit-invalidation");
    expectedActive++;
    token = join(coordinator, slot);
    coordinator.evict(TENANT, slot.key());
    assertThat(coordinator.awaitDecision(slot, token).kind()).isEqualTo(AwaitKind.INVALIDATED);
    releaseExactlyOnce(coordinator, slot, token, expectedActive);
    coordinator.finallyRelease(slot);
    expectedActive--;

    // Exit 5: timeout
    slot = leader(coordinator, "exit-timeout");
    expectedActive++;
    token = join(coordinator, slot);
    assertThat(coordinator.awaitDecision(slot, token, 100L).kind()).isEqualTo(AwaitKind.TIMED_OUT);
    releaseExactlyOnce(coordinator, slot, token, expectedActive);
    coordinator.finallyRelease(slot);
    expectedActive--;

    // Exit 6: interruption
    slot = leader(coordinator, "exit-interrupt");
    expectedActive++;
    token = join(coordinator, slot);
    Thread.currentThread().interrupt();
    assertThat(coordinator.awaitDecision(slot, token, 5_000L).kind()).isEqualTo(AwaitKind.INTERRUPTED);
    Thread.interrupted(); // clear flag before any further latch use
    releaseExactlyOnce(coordinator, slot, token, expectedActive);
    coordinator.finallyRelease(slot);
    expectedActive--;

    // Exit 7: local cancellation
    slot = leader(coordinator, "exit-cancel");
    expectedActive++;
    token = join(coordinator, slot);
    assertThat(coordinator.cancelWaiter(slot, token)).isTrue();
    assertThat(coordinator.awaitDecision(slot, token).kind()).isEqualTo(AwaitKind.CANCELLED);
    releaseExactlyOnce(coordinator, slot, token, expectedActive);
    coordinator.finallyRelease(slot);
    expectedActive--;

    assertThat(coordinator.activeSlotsForTest()).isZero();
  }

  private static void releaseExactlyOnce(
      PreviewCacheCoordinator coordinator, Slot slot, WaiterToken token, int expectedActiveSlots) {
    assertThat(slot.waiterCount()).isEqualTo(1);
    coordinator.releaseWaiter(slot, token); // the finally release: first call removes the token
    assertThat(slot.waiterCount()).isZero();
    coordinator.releaseWaiter(slot, token); // repeated: no-op
    assertThat(slot.waiterCount()).isZero();
    assertThat(coordinator.activeSlotsForTest()).isEqualTo(expectedActiveSlots); // waiter release never frees quota
  }

  /** After all 32 waiters exit through finally, a 33rd same-key request joins the still-PENDING Slot normally. */
  @Test
  void thirtyThirdWaiterJoinsAfterAllThirtyTwoExit() {
    PreviewCacheCoordinator coordinator = coordinator();
    Slot slot = leader(coordinator, "thirty-three");
    List<WaiterToken> tokens = new ArrayList<>();
    try {
      for (int i = 0; i < 32; i++) {
        tokens.add(join(coordinator, slot));
      }
      assertThat(coordinator.registerOrJoin(TENANT, slot.key()).role())
          .isEqualTo(Role.BYPASS_CAPACITY); // truly full: 33rd cannot join yet

      for (WaiterToken token : tokens) {
        assertThat(coordinator.cancelWaiter(slot, token)).isTrue();
      }
      for (WaiterToken token : tokens) {
        assertThat(coordinator.awaitDecision(slot, token).kind()).isEqualTo(AwaitKind.CANCELLED);
        coordinator.releaseWaiter(slot, token); // each finally frees its own seat exactly once
      }
      assertThat(slot.waiterCount()).isZero();

      Registration late = coordinator.registerOrJoin(TENANT, slot.key());
      assertThat(late.role()).isEqualTo(Role.WAITER); // 33rd joins normally now
      assertThat(slot.state()).isEqualTo(SlotState.PENDING);
      coordinator.releaseWaiter(slot, late.token());
    } finally {
      tokens.forEach(token -> coordinator.releaseWaiter(slot, token)); // idempotent cleanup
      coordinator.finallyRelease(slot);
    }
    assertThat(coordinator.activeSlotsForTest()).isZero();
  }

  /** Released tokens never revive: cancel/commit are no-ops and a late countDown changes no phase. */
  @Test
  void lateSignalsAfterReleaseNeverRevive() {
    PreviewCacheCoordinator coordinator = coordinator();
    Slot slot = leader(coordinator, "late-signals");
    WaiterToken token = join(coordinator, slot);
    try {
      coordinator.releaseWaiter(slot, token);
      assertThat(coordinator.cancelWaiter(slot, token)).isFalse(); // released: cancel has no effect
      assertThat(coordinator.commitDelivery(slot, token)).isEqualTo(CommitOutcome.TOKEN_RELEASED);
      token.done().countDown(); // stray late notification
      assertThat(token.phase()).isEqualTo(LocalPhase.WAITING); // no revival, no terminal phase chosen
      assertThat(slot.waiterCount()).isZero();

      WaiterToken committed = join(coordinator, slot);
      coordinator.decideSuccess(slot, storeablePublication("late-signals"));
      coordinator.awaitDecision(slot, committed);
      assertThat(coordinator.commitDelivery(slot, committed)).isEqualTo(CommitOutcome.COMMITTED);
      coordinator.releaseWaiter(slot, committed);
      assertThat(coordinator.commitDelivery(slot, committed))
          .isEqualTo(CommitOutcome.TOKEN_RELEASED); // released after delivery: nothing further is committed
      assertThat(coordinator.cancelWaiter(slot, committed)).isFalse();
      assertThat(committed.phase()).isEqualTo(LocalPhase.DELIVERED); // chosen terminal phase stands
    } finally {
      coordinator.releaseWaiter(slot, token);
      coordinator.finallyRelease(slot);
    }
  }
}
