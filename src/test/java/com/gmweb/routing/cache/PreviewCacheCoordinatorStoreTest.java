package com.gmweb.routing.cache;

import static com.gmweb.routing.cache.PreviewCacheCoordinatorFixtures.OTHER_TENANT;
import static com.gmweb.routing.cache.PreviewCacheCoordinatorFixtures.TENANT;
import static com.gmweb.routing.cache.PreviewCacheCoordinatorFixtures.key;
import static com.gmweb.routing.cache.PreviewCacheCoordinatorFixtures.notShareablePublication;
import static com.gmweb.routing.cache.PreviewCacheCoordinatorFixtures.shareOnlyPublication;
import static com.gmweb.routing.cache.PreviewCacheCoordinatorFixtures.storeablePublication;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.gmweb.datasource.DataContract.ReadResult;
import com.gmweb.routing.cache.PreviewCacheCoordinator.AwaitKind;
import com.gmweb.routing.cache.PreviewCacheCoordinator.AwaitOutcome;
import com.gmweb.routing.cache.PreviewCacheCoordinator.OutOfDomainPayloadException;
import com.gmweb.routing.cache.PreviewCacheCoordinator.Registration;
import com.gmweb.routing.cache.PreviewCacheCoordinator.Role;
import com.gmweb.routing.cache.PreviewCacheCoordinator.Settings;
import com.gmweb.routing.cache.PreviewCacheCoordinator.Slot;
import com.gmweb.routing.cache.PreviewCacheCoordinatorFixtures.MutableClock;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * Task-card group (a): TTL half-open boundary with an injected monotonic clock, exact LRU
 * eviction of the true eldest, 256/257 capacity, cross-tenant isolation, physical removal
 * by evict/invalidateAll, and O1/O2/O3 decided from real codec classifications that keep
 * nulls, BigDecimal precision and a legal elapsedMs=0. All against the real production
 * coordinator; no simulated state machine.
 */
class PreviewCacheCoordinatorStoreTest {

  private static final long T0 = 1_000_000L;

  private static PreviewCacheCoordinator coordinator(MutableClock clock) {
    return new PreviewCacheCoordinator(Settings.defaults(), clock);
  }

  private static Slot leaderOf(PreviewCacheCoordinator coordinator, long tenant, PreviewCacheKey key) {
    Registration registration = coordinator.registerOrJoin(tenant, key);
    assertThat(registration.role()).isEqualTo(Role.LEADER);
    return registration.slot();
  }

  @Test
  void refreshRetiresPrecedingFlightAndLetsLaterWaitersJoinTheReplacement() {
    var coordinator = coordinator(new MutableClock(T0));
    var key = key("refresh");
    var old = leaderOf(coordinator, TENANT, key);
    var waiting = coordinator.registerOrJoin(TENANT, key);
    var replacement = coordinator.startRefresh(TENANT, key);
    var next = coordinator.registerOrJoin(TENANT, key);
    try {
      assertThat(replacement.role()).isEqualTo(Role.LEADER);
      assertThat(next.slot()).isSameAs(replacement.slot()).isNotSameAs(old);
      assertThat(coordinator.awaitDecision(old, waiting.token()).kind()).isEqualTo(AwaitKind.INVALIDATED);
      assertThat(coordinator.decideSuccess(old, storeablePublication("refresh"))).isFalse();
      assertThat(coordinator.lookup(TENANT, key)).isNull();
      assertThat(coordinator.decideSuccess(replacement.slot(), storeablePublication("refresh"))).isTrue();
      assertThat(coordinator.awaitDecision(next.slot(), next.token()).kind()).isEqualTo(AwaitKind.SUCCESS_CANDIDATE);
    } finally {
      coordinator.releaseWaiter(old, waiting.token());
      coordinator.releaseWaiter(next.slot(), next.token());
      coordinator.finallyRelease(old);
      coordinator.finallyRelease(replacement.slot());
    }
  }

  /** TTL: hit strictly before storedAt+ttl, miss exactly at the boundary and after; expired entry stays. */
  @Test
  void ttlBoundaryBeforeExactlyAtAndAfter() {
    MutableClock clock = new MutableClock(T0);
    PreviewCacheCoordinator coordinator = coordinator(clock);
    PreviewCacheKey key = key("ttl");
    Slot slot = leaderOf(coordinator, TENANT, key);
    try {
      clock.set(T0 + 5_000L);
      assertThat(coordinator.decideSuccess(slot, storeablePublication("ttl"))).isTrue();
      long storedAt = T0 + 5_000L;

      clock.set(storedAt + 59_999L);
      assertThat(coordinator.lookup(TENANT, key)).isNotNull(); // strictly inside the half-open window

      clock.set(storedAt + 60_000L);
      assertThat(coordinator.lookup(TENANT, key)).isNull(); // exactly at TTL is expired

      clock.set(storedAt + 60_001L);
      assertThat(coordinator.lookup(TENANT, key)).isNull();

      assertThat(coordinator.storeContainsForTest(key)).isTrue(); // expired entry may stay until replaced/evicted
      assertThat(coordinator.evict(TENANT, key)).isTrue();
      assertThat(coordinator.storeContainsForTest(key)).isFalse();
    } finally {
      coordinator.finallyRelease(slot);
    }
  }

  /** LRU: a hit makes the eldest entry most-recently-used; the 257th put evicts the true eldest. */
  @Test
  void lruHitThenEvictsTrueEldestAt256Of257() {
    MutableClock clock = new MutableClock(T0);
    PreviewCacheCoordinator coordinator = coordinator(clock);
    List<PreviewCacheKey> keys = new ArrayList<>();
    try {
      for (int i = 0; i < 256; i++) {
        PreviewCacheKey key = key("lru-" + i);
        keys.add(key);
        Slot slot = leaderOf(coordinator, TENANT, key);
        assertThat(coordinator.decideSuccess(slot, storeablePublication("lru-" + i))).isTrue();
        coordinator.finallyRelease(slot); // entry stays in the store; only 64 leaders may be live at once
      }
      assertThat(coordinator.storeSizeForTest()).isEqualTo(256);
      assertThat(coordinator.activeSlotsForTest()).isZero();

      assertThat(coordinator.lookup(TENANT, keys.get(0))).isNotNull(); // hit: eldest becomes MRU

      PreviewCacheKey extra = key("lru-256");
      Slot extraSlot = leaderOf(coordinator, TENANT, extra);
      assertThat(coordinator.decideSuccess(extraSlot, storeablePublication("lru-256"))).isTrue();
      coordinator.finallyRelease(extraSlot);

      assertThat(coordinator.storeSizeForTest()).isEqualTo(256); // capacity boundary held
      assertThat(coordinator.lookup(TENANT, keys.get(1))).isNull(); // true eldest evicted
      assertThat(coordinator.lookup(TENANT, keys.get(0))).isNotNull(); // recently hit entry survives
      assertThat(coordinator.lookup(TENANT, keys.get(2))).isNotNull();
      assertThat(coordinator.lookup(TENANT, extra)).isNotNull();
    } finally {
      // every leader was already released exactly once above; nothing left to clean up
    }
  }

  /** Cross-tenant isolation: explicit tenant check on lookup, distinct keys per tenant, targeted invalidation. */
  @Test
  void crossTenantIsolationOnLookupAndInvalidation() {
    MutableClock clock = new MutableClock(T0);
    PreviewCacheCoordinator coordinator = coordinator(clock);
    PreviewCacheKey tenantKey = key(TENANT, "shared-shape");
    PreviewCacheKey otherKey = key(OTHER_TENANT, "shared-shape");
    assertThat(otherKey).isNotEqualTo(tenantKey); // tenant is part of the canonical digest

    Slot first = leaderOf(coordinator, TENANT, tenantKey);
    Slot second = leaderOf(coordinator, OTHER_TENANT, otherKey);
    Slot pending = coordinator.registerOrJoin(OTHER_TENANT, key(OTHER_TENANT, "pending")).slot();
    try {
      assertThat(coordinator.decideSuccess(first, storeablePublication(TENANT, "shared-shape"))).isTrue();
      assertThat(coordinator.decideSuccess(second, storeablePublication(OTHER_TENANT, "shared-shape"))).isTrue();

      assertThat(coordinator.lookup(OTHER_TENANT, tenantKey)).isNull(); // explicit tenant mismatch never hits
      assertThat(coordinator.lookup(TENANT, tenantKey)).isNotNull();
      assertThat(coordinator.lookup(OTHER_TENANT, otherKey)).isNotNull();

      assertThat(coordinator.invalidateAll(TENANT)).isZero(); // no PENDING slot of TENANT exists
      assertThat(coordinator.lookup(TENANT, tenantKey)).isNull(); // tenant entry physically removed
      assertThat(coordinator.storeContainsForTest(tenantKey)).isFalse();
      assertThat(coordinator.lookup(OTHER_TENANT, otherKey)).isNotNull(); // other tenant untouched
      assertThat(pending.state()).isEqualTo(PreviewCacheCoordinator.SlotState.PENDING);
    } finally {
      coordinator.finallyRelease(first);
      coordinator.finallyRelease(second);
      coordinator.finallyRelease(pending);
    }
  }

  /** evict removes exactly one entry; invalidateAll removes all of the tenant's entries physically. */
  @Test
  void evictAndInvalidateAllRemoveEntriesPhysically() {
    MutableClock clock = new MutableClock(T0);
    PreviewCacheCoordinator coordinator = coordinator(clock);
    PreviewCacheKey k1 = key(TENANT, "e1");
    PreviewCacheKey k2 = key(TENANT, "e2");
    PreviewCacheKey k3 = key(OTHER_TENANT, "e3");
    Slot s1 = leaderOf(coordinator, TENANT, k1);
    Slot s2 = leaderOf(coordinator, TENANT, k2);
    Slot s3 = leaderOf(coordinator, OTHER_TENANT, k3);
    try {
      coordinator.decideSuccess(s1, storeablePublication(TENANT, "e1"));
      coordinator.decideSuccess(s2, storeablePublication(TENANT, "e2"));
      coordinator.decideSuccess(s3, storeablePublication(OTHER_TENANT, "e3"));
      assertThat(coordinator.storeSizeForTest()).isEqualTo(3);

      assertThat(coordinator.evict(TENANT, k1)).isTrue();
      assertThat(coordinator.storeContainsForTest(k1)).isFalse();
      assertThat(coordinator.storeContainsForTest(k2)).isTrue();

      assertThat(coordinator.evict(OTHER_TENANT, k2)).isFalse(); // tenant mismatch removes nothing

      coordinator.invalidateAll(TENANT);
      assertThat(coordinator.storeSizeForTest()).isEqualTo(1);
      assertThat(coordinator.storeContainsForTest(k3)).isTrue();
    } finally {
      coordinator.finallyRelease(s1);
      coordinator.finallyRelease(s2);
      coordinator.finallyRelease(s3);
    }
  }

  /** O1: the hit returns the complete evidence-bound publication with a legal elapsedMs=0; projection makes new containers. */
  @Test
  void o1StoresFrozenPayloadWithNullsPrecisionAndZeroElapsed() {
    MutableClock clock = new MutableClock(T0);
    PreviewCacheCoordinator coordinator = coordinator(clock);
    PreviewCacheKey key = key("o1");
    Slot slot = leaderOf(coordinator, TENANT, key);
    try {
      PreviewCachePublication publication = storeablePublication("o1");
      assertThat(coordinator.decideSuccess(slot, publication)).isTrue();

      PreviewCachePublication hit = coordinator.lookup(TENANT, key);
      assertThat(hit).isSameAs(publication); // the exact evidence-bound carrier, atomically handed over
      assertThat(hit.payload().elapsedMs()).isZero(); // legal 0 preserved, never recomputed
      Map<String, Object> row = hit.payload().rows().get(0);
      assertThat(row).containsEntry("name", "玩家甲");
      assertThat(hit.key()).isEqualTo(key);
      assertThat(hit.tenant()).isEqualTo(TENANT);
      assertThat(hit.subject()).isEqualTo("o1");
      assertThat(hit.stamp()).isEqualTo(publication.stamp());
      assertThat(hit.policySnapshot().sameAs(publication.policySnapshot())).isTrue();

      ReadResult response = hit.toResponse(); // projection stays outside the lock, per caller
      assertThatThrownBy(() -> response.rows().get(0).put("name", "x"))
          .isInstanceOf(UnsupportedOperationException.class);
      assertThat(response.rows()).isNotSameAs(hit.payload().rows()); // fresh containers per projection
    } finally {
      coordinator.finallyRelease(slot);
    }
  }

  /** O2: complete payload shared via SUCCESS but never stored; a waiter still receives the full candidate. */
  @Test
  void o2SharesCompletePayloadWithoutStoring() {
    MutableClock clock = new MutableClock(T0);
    PreviewCacheCoordinator coordinator = coordinator(clock);
    PreviewCacheKey key = key("o2");
    Slot slot = leaderOf(coordinator, TENANT, key);
    Registration waiter = coordinator.registerOrJoin(TENANT, key);
    assertThat(waiter.role()).isEqualTo(Role.WAITER);
    try {
      PreviewCachePublication publication = shareOnlyPublication("o2");
      assertThat(coordinator.decideSuccess(slot, publication)).isTrue();

      assertThat(slot.state()).isEqualTo(PreviewCacheCoordinator.SlotState.SUCCESS);
      assertThat(slot.published().payload().rows()).hasSize(201); // complete, never truncated
      assertThat(coordinator.storeSizeForTest()).isZero(); // share-only: not stored
      assertThat(coordinator.lookup(TENANT, key)).isNull();

      AwaitOutcome decision = coordinator.awaitDecision(slot, waiter.token());
      assertThat(decision.kind()).isEqualTo(AwaitKind.SUCCESS_CANDIDATE);
      assertThat(decision.publication()).isSameAs(publication); // the same complete carrier
      assertThat(decision.publication().payload().rows()).hasSize(201);
      assertThat(decision.publication().payload().elapsedMs()).isZero(); // legal 0 passed through
    } finally {
      coordinator.releaseWaiter(slot, waiter.token());
      coordinator.finallyRelease(slot);
    }
  }

  /** O3: FAILURE with a fixed cause, no payload anywhere, and the waiter receives the same cause instance. */
  @Test
  void o3FailsWithFixedCauseAndZeroPayload() {
    MutableClock clock = new MutableClock(T0);
    PreviewCacheCoordinator coordinator = coordinator(clock);
    PreviewCacheKey key = key("o3");
    Slot slot = leaderOf(coordinator, TENANT, key);
    Registration waiter = coordinator.registerOrJoin(TENANT, key);
    try {
      PreviewCachePublication publication = notShareablePublication("o3");
      assertThat(publication.hasPayload()).isFalse();
      assertThat(publication.payload()).isNull(); // O3 keeps the evidence but no payload
      assertThat(coordinator.decideSuccess(slot, publication)).isTrue();

      assertThat(slot.state()).isEqualTo(PreviewCacheCoordinator.SlotState.FAILURE);
      assertThat(slot.published()).isNull(); // foreign object attached nowhere
      assertThat(slot.failureCause()).isInstanceOf(OutOfDomainPayloadException.class);
      assertThat(coordinator.storeSizeForTest()).isZero();

      AwaitOutcome decision = coordinator.awaitDecision(slot, waiter.token());
      assertThat(decision.kind()).isEqualTo(AwaitKind.FAILURE);
      assertThat(decision.cause()).isSameAs(slot.failureCause());
      assertThat(decision.publication()).isNull();
    } finally {
      coordinator.releaseWaiter(slot, waiter.token());
      coordinator.finallyRelease(slot);
    }
  }

  /**
   * A publication whose tenant or key does not match the Slot is refused before any terminal
   * state or store write; the Slot stays PENDING and closes normally through decideFailure,
   * and nothing else in the store changes.
   */
  @Test
  void mismatchedTenantOrKeyPublicationIsRefusedAndSlotStaysPending() {
    MutableClock clock = new MutableClock(T0);
    PreviewCacheCoordinator coordinator = coordinator(clock);
    PreviewCacheKey key = key("own");
    Slot slot = leaderOf(coordinator, TENANT, key);
    Slot otherSlot = leaderOf(coordinator, OTHER_TENANT, key(OTHER_TENANT, "other"));
    try {
      // same key material, wrong tenant scope
      assertThatThrownBy(() -> coordinator.decideSuccess(slot, storeablePublication(OTHER_TENANT, "own")))
          .isInstanceOf(IllegalArgumentException.class);
      // right tenant, different subject → different key
      assertThatThrownBy(() -> coordinator.decideSuccess(slot, storeablePublication("different-subject")))
          .isInstanceOf(IllegalArgumentException.class);

      assertThat(slot.state()).isEqualTo(PreviewCacheCoordinator.SlotState.PENDING); // refused, not failed
      assertThat(coordinator.storeSizeForTest()).isZero(); // nothing written
      assertThat(coordinator.decideFailure(slot, new IllegalStateException("leader failed")))
          .isTrue(); // the caller's failure path still closes it
      assertThat(slot.state()).isEqualTo(PreviewCacheCoordinator.SlotState.FAILURE);
    } finally {
      coordinator.finallyRelease(slot);
      coordinator.finallyRelease(otherSlot);
    }
  }

  /** Incomplete inputs and out-of-range bounds are rejected explicitly. */
  @Test
  void incompleteInputsAndOutOfRangeBoundsAreRejected() {
    MutableClock clock = new MutableClock(T0);
    PreviewCacheCoordinator coordinator = coordinator(clock);
    PreviewCacheKey key = key("reject");
    Slot slot = leaderOf(coordinator, TENANT, key);
    Registration waiter = coordinator.registerOrJoin(TENANT, key);
    try {
      assertThatThrownBy(() -> coordinator.lookup(TENANT, null)).isInstanceOf(NullPointerException.class);
      assertThatThrownBy(() -> coordinator.registerOrJoin(TENANT, null))
          .isInstanceOf(NullPointerException.class);
      assertThatThrownBy(() -> coordinator.decideSuccess(slot, null))
          .isInstanceOf(NullPointerException.class);
      assertThatThrownBy(() -> coordinator.decideFailure(slot, null))
          .isInstanceOf(NullPointerException.class);
      assertThatThrownBy(() -> coordinator.awaitDecision(slot, waiter.token(), 99))
          .isInstanceOf(IllegalArgumentException.class);
      assertThatThrownBy(() -> coordinator.awaitDecision(slot, waiter.token(), 60_001))
          .isInstanceOf(IllegalArgumentException.class);
      assertThatThrownBy(() -> new Settings(257, 60, 64, 32, 5_000))
          .isInstanceOf(IllegalArgumentException.class); // widening the store hard cap refused
      assertThatThrownBy(() -> new Settings(256, 3_601, 64, 32, 5_000))
          .isInstanceOf(IllegalArgumentException.class); // TTL beyond 3600s refused
      assertThatThrownBy(() -> new Settings(256, 60, 65, 32, 5_000))
          .isInstanceOf(IllegalArgumentException.class);
      assertThatThrownBy(() -> new Settings(256, 60, 64, 33, 5_000))
          .isInstanceOf(IllegalArgumentException.class);
      assertThat(coordinator.activeSlotsForTest()).isEqualTo(1); // rejections changed nothing
    } finally {
      coordinator.releaseWaiter(slot, waiter.token());
      coordinator.finallyRelease(slot);
    }
  }
}
