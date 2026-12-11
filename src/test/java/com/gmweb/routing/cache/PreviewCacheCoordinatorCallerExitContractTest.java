package com.gmweb.routing.cache;

import static com.gmweb.routing.cache.PreviewCacheCoordinatorFixtures.TENANT;
import static com.gmweb.routing.cache.PreviewCacheCoordinatorFixtures.key;
import static com.gmweb.routing.cache.PreviewCacheCoordinatorFixtures.storeablePublication;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.gmweb.routing.cache.PreviewCacheCoordinator.AwaitKind;
import com.gmweb.routing.cache.PreviewCacheCoordinator.AwaitOutcome;
import com.gmweb.routing.cache.PreviewCacheCoordinator.CommitOutcome;
import com.gmweb.routing.cache.PreviewCacheCoordinator.LocalPhase;
import com.gmweb.routing.cache.PreviewCacheCoordinator.Registration;
import com.gmweb.routing.cache.PreviewCacheCoordinator.Role;
import com.gmweb.routing.cache.PreviewCacheCoordinator.Settings;
import com.gmweb.routing.cache.PreviewCacheCoordinator.Slot;
import com.gmweb.routing.cache.PreviewCacheCoordinator.WaiterToken;
import com.gmweb.routing.cache.PreviewCacheCoordinatorFixtures.MutableClock;
import org.junit.jupiter.api.Test;

/**
 * Caller-side seven-exit finally evidence (V01 RELEASE-EVIDENCE-01). A small caller helper
 * drives the real production coordinator and releases its waiter token in a try/finally on
 * every exit — success, frame-B failure (a real controlled exception thrown outside the
 * lock), source failure, invalidation, timeout, interruption and cancellation. After each
 * exit the token is gone, waiter release never touches activeSlots, other waiters are
 * unaffected and a repeated release stays idempotent. No real authorization chain, no full
 * service, no mocked state machine: frame-B here is only a controlled outside-lock caller
 * step, not the future complete recheck.
 */
class PreviewCacheCoordinatorCallerExitContractTest {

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

  /**
   * Real caller-side waiter flow: one bounded await, the caller's own frame-B step outside
   * the lock (throwing here stands for a controlled frame-B failure), then commitDelivery.
   * The token is released in {@code finally} on every exit, including exceptional and
   * interrupted ones — this is the contract a future orchestration slice must keep.
   */
  private static AwaitOutcome callerWaiterFlow(PreviewCacheCoordinator coordinator, Slot slot,
      WaiterToken token, long waitMs, RuntimeException frameBFailure) {
    try {
      AwaitOutcome outcome = coordinator.awaitDecision(slot, token, waitMs);
      if (outcome.kind() == AwaitKind.SUCCESS_CANDIDATE) {
        runFrameB(frameBFailure); // controlled real exception, always outside the lock
        assertThat(coordinator.commitDelivery(slot, token)).isEqualTo(CommitOutcome.COMMITTED);
      }
      return outcome;
    } finally {
      coordinator.releaseWaiter(slot, token);
    }
  }

  private static void runFrameB(RuntimeException frameBFailure) {
    if (frameBFailure != null) {
      throw frameBFailure;
    }
  }

  /** Post-exit invariants: token removed exactly once, waiter release freed no leader quota, repeat is a no-op. */
  private static void assertFinallyReleased(PreviewCacheCoordinator coordinator, Slot slot,
      WaiterToken token, int expectedWaiters) {
    assertThat(slot.waiterCount()).isEqualTo(expectedWaiters);
    assertThat(coordinator.activeSlotsForTest()).isEqualTo(1); // the leader still occupies its slot
    coordinator.releaseWaiter(slot, token); // repeated release after the finally: idempotent no-op
    assertThat(slot.waiterCount()).isEqualTo(expectedWaiters);
    assertThat(coordinator.activeSlotsForTest()).isEqualTo(1);
  }

  /** Exit 1: success — candidate committed, then the finally release. */
  @Test
  void successExitCommitsAndFinallyReleases() {
    PreviewCacheCoordinator coordinator = coordinator();
    Slot slot = leader(coordinator, "caller-exit-success");
    WaiterToken token = join(coordinator, slot);
    try {
      coordinator.decideSuccess(slot, storeablePublication("caller-exit-success"));
      AwaitOutcome outcome = callerWaiterFlow(coordinator, slot, token, 5_000L, null);
      assertThat(outcome.kind()).isEqualTo(AwaitKind.SUCCESS_CANDIDATE);
      assertThat(token.phase()).isEqualTo(LocalPhase.DELIVERED);
      assertFinallyReleased(coordinator, slot, token, 0);
    } finally {
      coordinator.finallyRelease(slot);
    }
    assertThat(coordinator.activeSlotsForTest()).isZero();
  }

  /**
   * Exit 2: frame-B failure — the caller's controlled step throws a real exception outside
   * the lock; the original exception propagates, nothing is delivered, the finally release
   * still runs, and a second waiter on the same Slot is unaffected.
   */
  @Test
  void frameBFailurePropagatesOriginalAndFinallyReleases() {
    PreviewCacheCoordinator coordinator = coordinator();
    Slot slot = leader(coordinator, "caller-exit-b-failure");
    WaiterToken failing = join(coordinator, slot);
    WaiterToken other = join(coordinator, slot);
    RuntimeException frameBFailure = new RuntimeException("frame-B recheck failed");
    try {
      coordinator.decideSuccess(slot, storeablePublication("caller-exit-b-failure"));
      assertThatThrownBy(() -> callerWaiterFlow(coordinator, slot, failing, 5_000L, frameBFailure))
          .isSameAs(frameBFailure); // original caller failure, never rewritten or swallowed
      assertThat(failing.phase()).isEqualTo(LocalPhase.WAITING); // never committed: not delivered
      assertFinallyReleased(coordinator, slot, failing, 1); // the second waiter keeps its seat

      AwaitOutcome outcome = callerWaiterFlow(coordinator, slot, other, 5_000L, null);
      assertThat(outcome.kind()).isEqualTo(AwaitKind.SUCCESS_CANDIDATE); // other waiter unaffected
      assertThat(other.phase()).isEqualTo(LocalPhase.DELIVERED);
      assertFinallyReleased(coordinator, slot, other, 0);
    } finally {
      coordinator.finallyRelease(slot);
    }
    assertThat(coordinator.activeSlotsForTest()).isZero();
  }

  /** Exit 3: source failure — the original leader cause reaches the caller; finally releases. */
  @Test
  void sourceFailureExitPassesOriginalCauseAndFinallyReleases() {
    PreviewCacheCoordinator coordinator = coordinator();
    Slot slot = leader(coordinator, "caller-exit-source-failure");
    WaiterToken token = join(coordinator, slot);
    RuntimeException original = new RuntimeException("source read failed");
    try {
      coordinator.decideFailure(slot, original);
      AwaitOutcome outcome = callerWaiterFlow(coordinator, slot, token, 5_000L, null);
      assertThat(outcome.kind()).isEqualTo(AwaitKind.FAILURE);
      assertThat(outcome.cause()).isSameAs(original);
      assertFinallyReleased(coordinator, slot, token, 0);
    } finally {
      coordinator.finallyRelease(slot);
    }
    assertThat(coordinator.activeSlotsForTest()).isZero();
  }

  /** Exit 4: invalidation — the fixed invalidation outcome; finally releases, quota untouched. */
  @Test
  void invalidationExitFinallyReleases() {
    PreviewCacheCoordinator coordinator = coordinator();
    Slot slot = leader(coordinator, "caller-exit-invalidation");
    WaiterToken token = join(coordinator, slot);
    try {
      assertThat(coordinator.evict(TENANT, slot.key())).isTrue();
      AwaitOutcome outcome = callerWaiterFlow(coordinator, slot, token, 5_000L, null);
      assertThat(outcome.kind()).isEqualTo(AwaitKind.INVALIDATED);
      assertThat(outcome.cause())
          .isInstanceOf(PreviewCacheCoordinator.PreviewCacheInvalidatedException.class);
      assertFinallyReleased(coordinator, slot, token, 0);
    } finally {
      coordinator.finallyRelease(slot); // invalidation never freed the leader quota; the real end does
    }
    assertThat(coordinator.activeSlotsForTest()).isZero();
  }

  /** Exit 5: timeout — bounded await fixes TIMED_OUT; finally releases, late cancel stays refused. */
  @Test
  void timeoutExitFinallyReleases() {
    PreviewCacheCoordinator coordinator = coordinator();
    Slot slot = leader(coordinator, "caller-exit-timeout");
    WaiterToken token = join(coordinator, slot);
    try {
      AwaitOutcome outcome = callerWaiterFlow(coordinator, slot, token, 100L, null);
      assertThat(outcome.kind()).isEqualTo(AwaitKind.TIMED_OUT);
      assertThat(token.phase()).isEqualTo(LocalPhase.TIMED_OUT);
      assertFinallyReleased(coordinator, slot, token, 0);
      assertThat(coordinator.cancelWaiter(slot, token)).isFalse(); // released token never revives
    } finally {
      coordinator.finallyRelease(slot);
    }
    assertThat(coordinator.activeSlotsForTest()).isZero();
  }

  /** Exit 6: interruption — the flag is restored and the finally release still runs. */
  @Test
  void interruptionExitFinallyReleases() {
    PreviewCacheCoordinator coordinator = coordinator();
    Slot slot = leader(coordinator, "caller-exit-interrupt");
    WaiterToken token = join(coordinator, slot);
    try {
      Thread.currentThread().interrupt(); // the bounded await throws immediately
      AwaitOutcome outcome = callerWaiterFlow(coordinator, slot, token, 5_000L, null);
      assertThat(outcome.kind()).isEqualTo(AwaitKind.INTERRUPTED);
      assertThat(Thread.currentThread().isInterrupted()).isTrue(); // restored, not swallowed
      assertFinallyReleased(coordinator, slot, token, 0);
    } finally {
      Thread.interrupted(); // clear the test thread's flag for later latches
      coordinator.finallyRelease(slot);
    }
    assertThat(coordinator.activeSlotsForTest()).isZero();
  }

  /** Exit 7: local cancellation — accepted before the wait; finally releases, late commit refused. */
  @Test
  void cancellationExitFinallyReleases() {
    PreviewCacheCoordinator coordinator = coordinator();
    Slot slot = leader(coordinator, "caller-exit-cancel");
    WaiterToken token = join(coordinator, slot);
    try {
      assertThat(coordinator.cancelWaiter(slot, token)).isTrue();
      AwaitOutcome outcome = callerWaiterFlow(coordinator, slot, token, 5_000L, null);
      assertThat(outcome.kind()).isEqualTo(AwaitKind.CANCELLED);
      assertThat(token.phase()).isEqualTo(LocalPhase.CANCELLED);
      assertFinallyReleased(coordinator, slot, token, 0);
      assertThat(coordinator.commitDelivery(slot, token))
          .isEqualTo(CommitOutcome.TOKEN_RELEASED); // released: nothing is committed
    } finally {
      coordinator.finallyRelease(slot);
    }
    assertThat(coordinator.activeSlotsForTest()).isZero();
  }
}
