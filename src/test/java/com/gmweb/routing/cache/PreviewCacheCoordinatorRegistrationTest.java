package com.gmweb.routing.cache;

import static com.gmweb.routing.cache.PreviewCacheCoordinatorFixtures.TENANT;
import static com.gmweb.routing.cache.PreviewCacheCoordinatorFixtures.key;
import static org.assertj.core.api.Assertions.assertThat;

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
 * Task-card group (b): one leader per key, the 32/33 waiter boundary without replacement,
 * the 64/65 leader boundary with same-key join still allowed at full capacity, invalidated
 * old leaders still occupying all 64 slots until a real finally, one finally freeing exactly
 * one position, identity-conditional removal never deleting a newer same-key Slot, and
 * repeated releases never going negative. Real production coordinator throughout.
 */
class PreviewCacheCoordinatorRegistrationTest {

  private static PreviewCacheCoordinator coordinator() {
    return new PreviewCacheCoordinator(Settings.defaults(), new MutableClock(1_000_000L));
  }

  /** Two concurrent same-key requests: exactly one leader; the second joins as waiter; activeSlots counts once. */
  @Test
  void sameKeyRequestsYieldExactlyOneLeader() {
    PreviewCacheCoordinator coordinator = coordinator();
    PreviewCacheKey key = key("single-leader");
    Registration first = coordinator.registerOrJoin(TENANT, key);
    Registration second = coordinator.registerOrJoin(TENANT, key);
    try {
      assertThat(first.role()).isEqualTo(Role.LEADER);
      assertThat(second.role()).isEqualTo(Role.WAITER);
      assertThat(second.slot()).isSameAs(first.slot());
      assertThat(coordinator.activeSlotsForTest()).isEqualTo(1);
      assertThat(first.slot().waiterCount()).isEqualTo(1);
    } finally {
      coordinator.releaseWaiter(second.slot(), second.token());
      coordinator.finallyRelease(first.slot());
    }
    assertThat(coordinator.activeSlotsForTest()).isZero();
  }

  /** 32 live waiters join; the 33rd same-key request BYPASSes and never replaces the Slot. */
  @Test
  void waiterBoundary32JoinsAnd33rdBypassesWithoutReplacement() {
    PreviewCacheCoordinator coordinator = coordinator();
    PreviewCacheKey key = key("waiter-boundary");
    Registration leader = coordinator.registerOrJoin(TENANT, key);
    assertThat(leader.role()).isEqualTo(Role.LEADER);
    List<WaiterToken> tokens = new ArrayList<>();
    try {
      for (int i = 0; i < 32; i++) {
        Registration waiter = coordinator.registerOrJoin(TENANT, key);
        assertThat(waiter.role()).isEqualTo(Role.WAITER);
        assertThat(waiter.slot()).isSameAs(leader.slot());
        tokens.add(waiter.token());
      }
      assertThat(leader.slot().waiterCount()).isEqualTo(32);

      Registration overflow = coordinator.registerOrJoin(TENANT, key);
      assertThat(overflow.role()).isEqualTo(Role.BYPASS_CAPACITY);
      assertThat(overflow.slot()).isNull();
      assertThat(overflow.token()).isNull();
      assertThat(coordinator.joinableSlotForTest(key)).isSameAs(leader.slot()); // identity unchanged, not replaced
      assertThat(coordinator.activeSlotsForTest()).isEqualTo(1); // BYPASS registers nothing
    } finally {
      tokens.forEach(token -> coordinator.releaseWaiter(leader.slot(), token));
      coordinator.finallyRelease(leader.slot());
    }
  }

  /** 64 distinct leaders register; the 65th BYPASSes; a same-key join still succeeds at full capacity (J1 > J4). */
  @Test
  void leaderBoundary64And65WithSameKeyJoinAtFullCapacity() {
    PreviewCacheCoordinator coordinator = coordinator();
    List<Slot> leaders = new ArrayList<>();
    PreviewCacheKey first = key("cap-0");
    try {
      for (int i = 0; i < 64; i++) {
        Registration registration = coordinator.registerOrJoin(TENANT, i == 0 ? first : key("cap-" + i));
        assertThat(registration.role()).isEqualTo(Role.LEADER);
        leaders.add(registration.slot());
      }
      assertThat(coordinator.activeSlotsForTest()).isEqualTo(64);

      Registration overflow = coordinator.registerOrJoin(TENANT, key("cap-65"));
      assertThat(overflow.role()).isEqualTo(Role.BYPASS_CAPACITY); // J4: no joinable slot, full 64

      Registration join = coordinator.registerOrJoin(TENANT, first); // J1 outranks global capacity
      assertThat(join.role()).isEqualTo(Role.WAITER);
      assertThat(join.slot()).isSameAs(leaders.get(0));
      coordinator.releaseWaiter(leaders.get(0), join.token());
    } finally {
      leaders.forEach(coordinator::finallyRelease);
    }
    assertThat(coordinator.activeSlotsForTest()).isZero();
  }

  /** 64 invalidated old leaders still occupy all 64 slots; one real finally frees exactly one position. */
  @Test
  void invalidatedLeadersStillOccupyUntilFinally() {
    PreviewCacheCoordinator coordinator = coordinator();
    List<Slot> leaders = new ArrayList<>();
    try {
      for (int i = 0; i < 64; i++) {
        leaders.add(coordinator.registerOrJoin(TENANT, key("stale-" + i)).slot());
      }
      assertThat(coordinator.invalidateAll(TENANT)).isEqualTo(64);
      leaders.forEach(slot -> assertThat(slot.state()).isEqualTo(SlotState.INVALIDATED));
      assertThat(coordinator.activeSlotsForTest()).isEqualTo(64); // invalidation never frees quota

      assertThat(coordinator.registerOrJoin(TENANT, key("fresh")).role())
          .isEqualTo(Role.BYPASS_CAPACITY); // still full while old leaders run

      coordinator.finallyRelease(leaders.get(0)); // one real finish frees exactly one position
      assertThat(coordinator.activeSlotsForTest()).isEqualTo(63);
      leaders.remove(0);

      Registration fresh = coordinator.registerOrJoin(TENANT, key("fresh"));
      assertThat(fresh.role()).isEqualTo(Role.LEADER);
      leaders.add(fresh.slot());
    } finally {
      leaders.forEach(coordinator::finallyRelease);
    }
    assertThat(coordinator.activeSlotsForTest()).isZero();
  }

  /** Old leader's late finally never deletes the newer same-key Slot; repeated releases never decrement twice. */
  @Test
  void oldFinallyDoesNotRemoveNewSameKeySlotAndRepeatIsNoOp() {
    PreviewCacheCoordinator coordinator = coordinator();
    PreviewCacheKey key = key("identity");
    Slot stale = coordinator.registerOrJoin(TENANT, key).slot();
    assertThat(coordinator.evict(TENANT, key)).isTrue(); // INVALIDATED and identity-removed, still PENDING-free
    assertThat(stale.state()).isEqualTo(SlotState.INVALIDATED);

    Registration renewed = coordinator.registerOrJoin(TENANT, key); // same key, new Slot instance
    assertThat(renewed.role()).isEqualTo(Role.LEADER);
    Slot fresh = renewed.slot();
    assertThat(fresh).isNotSameAs(stale);
    assertThat(coordinator.activeSlotsForTest()).isEqualTo(2);
    try {
      coordinator.finallyRelease(stale); // late finally of the old leader
      assertThat(coordinator.joinableSlotForTest(key)).isSameAs(fresh); // new Slot survives
      assertThat(coordinator.activeSlotsForTest()).isEqualTo(1);

      coordinator.finallyRelease(stale); // repeated release: no double decrement, never negative
      assertThat(coordinator.activeSlotsForTest()).isEqualTo(1);
      assertThat(coordinator.joinableSlotForTest(key)).isSameAs(fresh);
    } finally {
      coordinator.finallyRelease(fresh);
    }
    assertThat(coordinator.activeSlotsForTest()).isZero();
  }

  /** Repeated finallyRelease on a plain leader never drives activeSlots negative. */
  @Test
  void repeatedFinallyReleaseNeverGoesNegative() {
    PreviewCacheCoordinator coordinator = coordinator();
    Slot slot = coordinator.registerOrJoin(TENANT, key("repeat")).slot();
    coordinator.finallyRelease(slot);
    coordinator.finallyRelease(slot);
    coordinator.finallyRelease(slot);
    assertThat(coordinator.activeSlotsForTest()).isZero();
    assertThat(slot.released()).isTrue();
  }
}
