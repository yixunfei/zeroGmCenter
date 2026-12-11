package com.gmweb.routing.cache;

import static com.gmweb.routing.cache.PreviewCacheCoordinatorFixtures.TENANT;
import static com.gmweb.routing.cache.PreviewCacheCoordinatorFixtures.key;
import static com.gmweb.routing.cache.PreviewCacheCoordinatorFixtures.storeablePublication;
import static org.assertj.core.api.Assertions.assertThat;

import com.gmweb.routing.cache.PreviewCacheCoordinator.AwaitKind;
import com.gmweb.routing.cache.PreviewCacheCoordinator.AwaitOutcome;
import com.gmweb.routing.cache.PreviewCacheCoordinator.CommitOutcome;
import com.gmweb.routing.cache.PreviewCacheCoordinator.Registration;
import com.gmweb.routing.cache.PreviewCacheCoordinator.Role;
import com.gmweb.routing.cache.PreviewCacheCoordinator.Settings;
import com.gmweb.routing.cache.PreviewCacheCoordinator.Slot;
import com.gmweb.routing.cache.PreviewCacheCoordinator.SlotState;
import com.gmweb.routing.cache.PreviewCacheCoordinator.WaiterToken;
import com.gmweb.routing.cache.PreviewCacheCoordinatorFixtures.BlockingGate;
import com.gmweb.routing.cache.PreviewCacheCoordinatorFixtures.GatedHooks;
import com.gmweb.routing.cache.PreviewCacheCoordinatorFixtures.MutableClock;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

/**
 * Task-card group (c): both orderings of eviction/invalidation versus the leader's terminal
 * decision cover the "decided inside the lock, waiters not yet woken outside it" window via
 * the package-private one-shot gate seam. Competing decideSuccess/decideFailure calls can
 * never change a decided terminal state or its published content; after a success-first
 * eviction the existing waiters still receive the original candidate while new requests
 * cannot join the old Slot. Threads are joined in finally and every wait is bounded.
 */
class PreviewCacheCoordinatorTerminalRaceTest {

  private static final long T0 = 1_000_000L;

  /**
   * Invalidation-first: evict fixes INVALIDATED inside the lock, then pauses before waking
   * (gated). In that window the leader's decideSuccess/decideFailure are both refused, the
   * store stays unwritten, and no "keep waiting" result exists; once released, the waiter
   * reads the fixed INVALIDATED outcome with the same fixed cause.
   */
  @Test
  void invalidationFirstWindowRefusesBackfillAndWakesWithFixedOutcome() throws Exception {
    BlockingGate gate = new BlockingGate();
    PreviewCacheCoordinator coordinator =
        new PreviewCacheCoordinator(Settings.defaults(), new MutableClock(T0), GatedHooks.onWakeup(gate));
    PreviewCacheKey key = key("inv-first");
    Slot slot = coordinator.registerOrJoin(TENANT, key).slot();
    Registration waiter = coordinator.registerOrJoin(TENANT, key);
    AtomicReference<Throwable> evictError = new AtomicReference<>();
    CountDownLatch evictDone = new CountDownLatch(1);
    Thread evictor = new Thread(() -> {
      try {
        coordinator.evict(TENANT, key); // decides INVALIDATED in-lock, then blocks in the gate
      } catch (Throwable error) {
        evictError.set(error);
      } finally {
        evictDone.countDown();
      }
    });
    evictor.start();
    try {
      gate.awaitEntered(); // INVALIDATED is fixed, countDown has not happened yet

      assertThat(slot.state()).isEqualTo(SlotState.INVALIDATED);
      assertThat(slot.failureCause())
          .isInstanceOf(PreviewCacheCoordinator.PreviewCacheInvalidatedException.class);
      assertThat(coordinator.decideSuccess(slot, storeablePublication("inv-first"))).isFalse(); // old leader cannot backfill
      assertThat(coordinator.decideFailure(slot, new RuntimeException("late"))).isFalse();
      assertThat(coordinator.storeSizeForTest()).isZero(); // nothing written
      assertThat(coordinator.joinableSlotForTest(key)).isNull(); // identity-removed already
      assertThat(coordinator.activeSlotsForTest()).isEqualTo(1); // invalidation never frees quota
    } finally {
      gate.open();
      assertThat(evictDone.await(10, TimeUnit.SECONDS)).isTrue();
      evictor.join(10_000L);
    }
    assertThat(evictError.get()).isNull();

    AwaitOutcome decision = coordinator.awaitDecision(slot, waiter.token());
    assertThat(decision.kind()).isEqualTo(AwaitKind.INVALIDATED);
    assertThat(decision.cause()).isSameAs(slot.failureCause()); // fixed invalidation cause, same instance
    assertThat(decision.publication()).isNull();
    coordinator.releaseWaiter(slot, waiter.token());
    coordinator.finallyRelease(slot);
    assertThat(coordinator.activeSlotsForTest()).isZero();
  }

  /**
   * Success-first: decideSuccess fixes SUCCESS + published and writes the store atomically,
   * then pauses before waking (gated). In that window a refresh removes only the store
   * entry — the SUCCESS and published content are never revoked — competing decisions are
   * refused, and a new same-key request registers a NEW Slot instead of joining the old
   * one. After release the waiter still receives the original candidate and commits.
   */
  @Test
  void successFirstWindowRefreshKeepsPublishedAndNewRequestCannotJoinOldSlot() throws Exception {
    BlockingGate gate = new BlockingGate();
    PreviewCacheCoordinator coordinator =
        new PreviewCacheCoordinator(Settings.defaults(), new MutableClock(T0), GatedHooks.onWakeup(gate));
    PreviewCacheKey key = key("ok-first");
    Slot slot = coordinator.registerOrJoin(TENANT, key).slot();
    Registration waiter = coordinator.registerOrJoin(TENANT, key);
    AtomicReference<Throwable> decideError = new AtomicReference<>();
    CountDownLatch decideDone = new CountDownLatch(1);
    PreviewCachePublication publication = storeablePublication("ok-first");
    Thread decider = new Thread(() -> {
      try {
        assertThat(coordinator.decideSuccess(slot, publication)).isTrue();
      } catch (Throwable error) {
        decideError.set(error);
      } finally {
        decideDone.countDown();
      }
    });
    decider.start();
    Slot renewed = null;
    try {
      gate.awaitEntered(); // SUCCESS + published fixed, store written, waiters not yet woken

      assertThat(slot.state()).isEqualTo(SlotState.SUCCESS);
      assertThat(slot.published()).isNotNull();
      assertThat(coordinator.storeContainsForTest(key)).isTrue();

      assertThat(coordinator.evict(TENANT, key)).isTrue(); // refresh: store entry only
      assertThat(coordinator.storeContainsForTest(key)).isFalse();
      assertThat(slot.state()).isEqualTo(SlotState.SUCCESS); // never revoked
      assertThat(slot.published()).isNotNull();
      assertThat(coordinator.decideFailure(slot, new RuntimeException("late"))).isFalse();
      assertThat(coordinator.decideSuccess(slot, publication)).isFalse();

      Registration fresh = coordinator.registerOrJoin(TENANT, key);
      assertThat(fresh.role()).isEqualTo(Role.LEADER); // new request never joins the old Slot
      assertThat(fresh.slot()).isNotSameAs(slot);
      assertThat(coordinator.joinableSlotForTest(key)).isSameAs(fresh.slot());
      renewed = fresh.slot();
    } finally {
      gate.open();
      assertThat(decideDone.await(10, TimeUnit.SECONDS)).isTrue();
      decider.join(10_000L);
    }
    assertThat(decideError.get()).isNull();

    AwaitOutcome decision = coordinator.awaitDecision(slot, waiter.token());
    assertThat(decision.kind()).isEqualTo(AwaitKind.SUCCESS_CANDIDATE); // original candidate survives
    assertThat(decision.publication()).isSameAs(slot.published());
    assertThat(coordinator.commitDelivery(slot, waiter.token())).isEqualTo(CommitOutcome.COMMITTED);
    coordinator.releaseWaiter(slot, waiter.token());
    coordinator.finallyRelease(slot);
    coordinator.finallyRelease(renewed);
    assertThat(coordinator.activeSlotsForTest()).isZero();
  }
}
