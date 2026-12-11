package com.gmweb.platform;

import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.Optional;

/** Cache-backed fixed-window limiter. Works single-node in memory and clustered on Redis. */
@Component
public class CacheRateLimiter implements RateLimiter {
  private final CacheStore cache;

  public CacheRateLimiter(CacheStore cache) {
    this.cache = cache;
  }

  @Override
  public Decision check(String tenantScope, String bucket, int limit, Duration window) {
    return check(tenantScope, bucket, limit, window, 1);
  }

  @Override
  public Decision check(String tenantScope, String bucket, int limit, Duration window, long cost) {
    if (limit <= 0) return new Decision(false, 0, window == null ? 60 : window.toSeconds());
    Duration effective = window == null ? Duration.ofMinutes(1) : window;
    String windowKey = "rl:" + tenantScope + ":" + bucket + ":" + (System.currentTimeMillis() / effective.toMillis());
    long used = cache.increment(windowKey, Math.max(1, cost), effective);
    if (used > limit) return new Decision(false, 0, Math.max(1, effective.toSeconds()));
    return new Decision(true, Math.max(0, limit - used), 0);
  }

  /** Reads a counter without incrementing it, used by dashboards. */
  public Optional<Long> peek(String tenantScope, String bucket, Duration window) {
    Duration effective = window == null ? Duration.ofMinutes(1) : window;
    String windowKey = "rl:" + tenantScope + ":" + bucket + ":" + (System.currentTimeMillis() / effective.toMillis());
    return cache.get(windowKey).map(Long::parseLong);
  }
}
