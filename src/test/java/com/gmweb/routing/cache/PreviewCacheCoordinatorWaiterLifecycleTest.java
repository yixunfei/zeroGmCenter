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
import com.gmweb.routing.cache.PreviewCacheCoordinator.Settings;
import com.gmweb.routing.cache.PreviewCacheCoordinator.Slot;
import com.gmweb.routing.cache.PreviewCacheCoordinator.SlotState;
import com.gmweb.routing.cache.PreviewCacheCoordinatorFixtures.MutableClock;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

/**
 * Task-card group (d): success with no cancellation; w1 cancelled while w2 and the leader
 * still succeed; cancellation accepted after SUCCESS but before commit refuses delivery;
 * cancellation during the caller-controlled frame-B recheck refuses the later commit; a
 * late cancel after DELIVERED has no effect. Frame-B stays a controlled call outside the
 * lock — these tests never pretend to be the full authorization recheck.
 */
class PreviewCacheCoordinatorWaiterLifecycleTest {

  private static final long T0 = 1_000_000L;

  private static PreviewCacheCoordinator coordinator() {
    return new PreviewCacheCoordinator(Settings.defaults(), new MutableClock(T0));
  }

  private static Registration leader(PreviewCacheCoordinator coordinator, PreviewCacheKey key) {
    Registration registration = coordinator.registerOrJoin(TENANT, key);
    assertThat(registration.role()).isEqualTo(PreviewCacheCoordinator.Role.LEADER);
    return registration;
  }

  /** No cancellation anywhere: an ordinary wake is never judged as cancel; commit delivers normally. */
  @Test
  void noCancelSuccessPathDelivers() {
    PreviewCacheCoordinator coordinator = coordinator();
    Slot slot = leader(coordinator, key("plain")).slot();
    Registration waiter = coordinator.registerOrJoin(TENANT, slot.key());
    try {
      assertThat(coordinator.decideSuccess(slot, storeablePublication("plain"))).isTrue();

      AwaitOutcome decision = coordinator.awaitDecision(slot, waiter.token());
      assertThat(decision.kind()).isEqualTo(AwaitKind.SUCCESS_CANDIDATE);
      assertThat(waiter.token().phase()).isEqualTo(LocalPhase.WAITING); // ordinary wake ≠ cancel
      assertThat(coordinator.commitDelivery(slot, waiter.token())).isEqualTo(CommitOutcome.COMMITTED);
      assertThat(waiter.token().phase()).isEqualTo(LocalPhase.DELIVERED);
      assertThat(slot.state()).isEqualTo(SlotState.SUCCESS);
    } finally {
      coordinator.releaseWaiter(slot, waiter.token());
      coordinator.finallyRelease(slot);
    }
  }

  /** w1 cancelled locally; w2 and the leader continue to success untouched. */
  @Test
  void w1CancelledWhileW2AndLeaderSucceed() {
    PreviewCacheCoordinator coordinator = coordinator();
    Slot slot = leader(coordinator, key("w1-cancel")).slot();
    Registration w1 = coordinator.registerOrJoin(TENANT, slot.key());
    Registration w2 = coordinator.registerOrJoin(TENANT, slot.key());
    try {
      assertThat(coordinator.cancelWaiter(slot, w1.token())).isTrue();
      AwaitOutcome cancelled = coordinator.awaitDecision(slot, w1.token());
      assertThat(cancelled.kind()).isEqualTo(AwaitKind.CANCELLED); // cancellation beats Slot SUCCESS later

      assertThat(coordinator.decideSuccess(slot, storeablePublication("w1-cancel"))).isTrue(); // leader unaffected
      AwaitOutcome delivered = coordinator.awaitDecision(slot, w2.token());
      assertThat(delivered.kind()).isEqualTo(AwaitKind.SUCCESS_CANDIDATE);
      assertThat(coordinator.commitDelivery(slot, w2.token())).isEqualTo(CommitOutcome.COMMITTED);

      assertThat(w1.token().phase()).isEqualTo(LocalPhase.CANCELLED);
      assertThat(w2.token().phase()).isEqualTo(LocalPhase.DELIVERED);
      assertThat(slot.state()).isEqualTo(SlotState.SUCCESS); // Slot success never revokes the local cancel
      assertThat(slot.published()).isNotNull();
    } finally {
      coordinator.releaseWaiter(slot, w1.token());
      coordinator.releaseWaiter(slot, w2.token());
      coordinator.finallyRelease(slot);
    }
  }

  /** SUCCESS decided, waiter woken but not yet committed: cancel is accepted and commit is refused. */
  @Test
  void cancelAfterSuccessBeforeCommitRefusesDelivery() {
    PreviewCacheCoordinator coordinator = coordinator();
    Slot slot = leader(coordinator, key("cancel-before-commit")).slot();
    Registration waiter = coordinator.registerOrJoin(TENANT, slot.key());
    try {
      assertThat(coordinator.decideSuccess(slot, storeablePublication("cancel-before-commit"))).isTrue();
      AwaitOutcome decision = coordinator.awaitDecision(slot, waiter.token());
      assertThat(decision.kind()).isEqualTo(AwaitKind.SUCCESS_CANDIDATE); // candidate only, not delivered

      assertThat(coordinator.cancelWaiter(slot, waiter.token())).isTrue(); // cancel wins before commit
      assertThat(coordinator.commitDelivery(slot, waiter.token()))
          .isEqualTo(CommitOutcome.REJECTED_CANCELLED);
      assertThat(waiter.token().phase()).isEqualTo(LocalPhase.CANCELLED);
    } finally {
      coordinator.releaseWaiter(slot, waiter.token());
      coordinator.finallyRelease(slot);
    }
  }

  /** Cancel lands while the caller's frame-B recheck runs outside the lock; the later commit is refused. */
  @Test
  void cancelDuringFrameBRecheckRefusesCommit() throws Exception {
    PreviewCacheCoordinator coordinator = coordinator();
    Slot slot = leader(coordinator, key("cancel-in-b")).slot();
    Registration waiter = coordinator.registerOrJoin(TENANT, slot.key());
    CountDownLatch insideB = new CountDownLatch(1);
    CountDownLatch cancelDone = new CountDownLatch(1);
    AtomicReference<CommitOutcome> commit = new AtomicReference<>();
    AtomicReference<Throwable> waiterError = new AtomicReference<>();
    Thread waiting = new Thread(() -> {
      try {
        AwaitOutcome decision = coordinator.awaitDecision(slot, waiter.token());
        assertThat(decision.kind()).isEqualTo(AwaitKind.SUCCESS_CANDIDATE);
        insideB.countDown(); // caller-controlled frame-B recheck in progress (outside the lock)
        if (!cancelDone.await(10, TimeUnit.SECONDS)) {
          throw new AssertionError("cancel never arrived");
        }
        commit.set(coordinator.commitDelivery(slot, waiter.token())); // B "passed" but cancel was accepted
      } catch (Throwable error) {
        waiterError.set(error);
      }
    });
    try {
      assertThat(coordinator.decideSuccess(slot, storeablePublication("cancel-in-b"))).isTrue();
      waiting.start();
      assertThat(insideB.await(10, TimeUnit.SECONDS)).isTrue();
      assertThat(coordinator.cancelWaiter(slot, waiter.token())).isTrue();
      cancelDone.countDown();
      waiting.join(10_000L);
    } finally {
      cancelDone.countDown(); // never leave the thread blocked on failure paths
      waiting.join(10_000L);
      coordinator.releaseWaiter(slot, waiter.token());
      coordinator.finallyRelease(slot);
    }
    assertThat(waiterError.get()).isNull();
    assertThat(commit.get()).isEqualTo(CommitOutcome.REJECTED_CANCELLED);
    assertThat(waiter.token().phase()).isEqualTo(LocalPhase.CANCELLED);
  }

  /** After DELIVERED, a late cancel is a no-op; a repeated commit is idempotent without re-projection. */
  @Test
  void lateCancelAfterDeliveredHasNoEffect() {
    PreviewCacheCoordinator coordinator = coordinator();
    Slot slot = leader(coordinator, key("late-cancel")).slot();
    Registration waiter = coordinator.registerOrJoin(TENANT, slot.key());
    try {
      assertThat(coordinator.decideSuccess(slot, storeablePublication("late-cancel"))).isTrue();
      assertThat(coordinator.awaitDecision(slot, waiter.token()).kind())
          .isEqualTo(AwaitKind.SUCCESS_CANDIDATE);
      assertThat(coordinator.commitDelivery(slot, waiter.token())).isEqualTo(CommitOutcome.COMMITTED);

      assertThat(coordinator.cancelWaiter(slot, waiter.token())).isFalse(); // DELIVERED: cancel has no effect
      assertThat(waiter.token().phase()).isEqualTo(LocalPhase.DELIVERED);
      assertThat(coordinator.commitDelivery(slot, waiter.token()))
          .isEqualTo(CommitOutcome.ALREADY_DELIVERED); // idempotent, no repeated projection
      assertThat(waiter.token().phase()).isEqualTo(LocalPhase.DELIVERED);
    } finally {
      coordinator.releaseWaiter(slot, waiter.token());
      coordinator.finallyRelease(slot);
    }
    assertThat(coordinator.cancelWaiter(slot, waiter.token())).isFalse(); // released: still no effect
  }
}
