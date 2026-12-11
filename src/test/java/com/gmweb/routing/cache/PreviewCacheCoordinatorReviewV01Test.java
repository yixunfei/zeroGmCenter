package com.gmweb.routing.cache;

import static com.gmweb.routing.cache.PreviewCacheCoordinatorFixtures.*;
import static org.assertj.core.api.Assertions.*;

import com.gmweb.routing.cache.PreviewCacheCoordinator.Settings;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;

/** Independent, bounded regression probes for COORDINATOR D01. */
class PreviewCacheCoordinatorReviewV01Test {
  @Test
  void injectedClockMustRunOutsideMetadataLock() throws Exception {
    Object[] lock = new Object[1];
    AtomicBoolean observedInside = new AtomicBoolean();
    var coordinator = new PreviewCacheCoordinator(Settings.defaults(), () -> {
      observedInside.set(Thread.holdsLock(lock[0]));
      return 0L;
    });
    var field = PreviewCacheCoordinator.class.getDeclaredField("metaLock");
    field.setAccessible(true);
    lock[0] = field.get(coordinator);
    var slot = coordinator.registerOrJoin(TENANT, key("clock-lock")).slot();
    try {
      coordinator.decideSuccess(slot, storeablePublication("clock-lock"));
      assertThat(observedInside).isFalse();
    } finally {
      coordinator.finallyRelease(slot);
    }
  }

  @Test
  void clockFailureMustNotLeaveUnpublishedSuccess() {
    var failure = new IllegalStateException("clock unavailable");
    var coordinator = new PreviewCacheCoordinator(Settings.defaults(), () -> { throw failure; });
    var cacheKey = key("clock-failure");
    var slot = coordinator.registerOrJoin(TENANT, cacheKey).slot();
    var waiter = coordinator.registerOrJoin(TENANT, cacheKey);
    try {
      assertThatThrownBy(() -> coordinator.decideSuccess(slot, storeablePublication("clock-failure")))
          .isSameAs(failure);
      assertThat(coordinator.decideFailure(slot, failure)).isTrue();
      var result = coordinator.awaitDecision(slot, waiter.token(), 100);
      assertThat(result.kind()).isEqualTo(PreviewCacheCoordinator.AwaitKind.FAILURE);
      assertThat(result.cause()).isSameAs(failure);
    } finally {
      coordinator.releaseWaiter(slot, waiter.token());
      coordinator.finallyRelease(slot);
    }
  }

  @Test
  void replacingExpiredEntryMustMakeItMostRecentlyUsed() {
    var clock = new MutableClock(0);
    var coordinator = new PreviewCacheCoordinator(new Settings(2, 60, 64, 32, 100), clock);
    var a = key("lru-a");
    var b = key("lru-b");
    var c = key("lru-c");
    publish(coordinator, "lru-a");
    clock.set(1);
    publish(coordinator, "lru-b");
    clock.set(60_000);
    assertThat(coordinator.lookup(TENANT, a)).isNull();
    publish(coordinator, "lru-a");
    publish(coordinator, "lru-c");
    assertThat(coordinator.storeContainsForTest(a)).isTrue();
    assertThat(coordinator.storeContainsForTest(b)).isFalse();
    assertThat(coordinator.storeSizeForTest()).isEqualTo(2);
  }

  private static void publish(PreviewCacheCoordinator coordinator, String subject) {
    var slot = coordinator.registerOrJoin(TENANT, key(subject)).slot();
    try {
      assertThat(coordinator.decideSuccess(slot, storeablePublication(subject))).isTrue();
    } finally {
      coordinator.finallyRelease(slot);
    }
  }
}
