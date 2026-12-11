package com.gmweb.platform;

import java.time.Duration;
import java.util.Optional;

/**
 * Key/value cache with atomic counters and short-lived locks (roadmap 4.9).
 *
 * <p>The in-process implementation is the default and is correct for a single node; the
 * Redis implementation takes over when `app.platform.redis.enabled=true`, which is what
 * makes the API stateless and safe to scale horizontally.
 */
public interface CacheStore {
  Optional<String> get(String key);

  void put(String key, String value, Duration ttl);

  void evict(String key);

  long increment(String key, long delta, Duration ttl);

  /**
   * Acquires a mutual-exclusion lock. Returns empty when another holder owns it, so
   * callers can degrade instead of double-executing a guarded operation.
   */
  Optional<LockHandle> lock(String key, Duration lease);

  boolean isDistributed();

  interface LockHandle extends AutoCloseable {
    String key();

    @Override
    void close();
  }
}
