package com.gmweb.platform;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/** Single-node cache used for local development and tests. */
@Component
@ConditionalOnProperty(name = "app.platform.redis.enabled", havingValue = "false", matchIfMissing = true)
public class InMemoryCacheStore implements CacheStore {
  private record Entry(String value, Instant expiresAt) {
    boolean expired(Instant now) {
      return expiresAt != null && now.isAfter(expiresAt);
    }
  }

  private final Map<String, Entry> values = new ConcurrentHashMap<>();
  private final Map<String, AtomicLong> counters = new ConcurrentHashMap<>();
  private final Map<String, Instant> locks = new ConcurrentHashMap<>();

  @Override
  public Optional<String> get(String key) {
    Entry entry = values.get(key);
    if (entry == null) return Optional.empty();
    if (entry.expired(Instant.now())) {
      values.remove(key);
      return Optional.empty();
    }
    return Optional.of(entry.value());
  }

  @Override
  public void put(String key, String value, Duration ttl) {
    values.put(key, new Entry(value, ttl == null ? null : Instant.now().plus(ttl)));
  }

  @Override
  public void evict(String key) {
    values.remove(key);
  }

  @Override
  public long increment(String key, long delta, Duration ttl) {
    return counters.computeIfAbsent(key, ignored -> new AtomicLong()).addAndGet(delta);
  }

  @Override
  public Optional<LockHandle> lock(String key, Duration lease) {
    Instant now = Instant.now();
    Instant expiry = now.plus(lease == null ? Duration.ofSeconds(60) : lease);
    Instant[] outcome = new Instant[1];
    locks.compute(key, (existingKey, current) -> {
      if (current == null || now.isAfter(current)) {
        outcome[0] = expiry;
        return expiry;
      }
      return current;
    });
    if (outcome[0] == null) return Optional.empty();
    return Optional.of(new Handle(key, locks, outcome[0]));
  }

  @Override
  public boolean isDistributed() {
    return false;
  }

  private record Handle(String key, Map<String, Instant> locks, Instant expiry) implements LockHandle {
    @Override
    public void close() {
      // Only the holder that still owns the lease may release it.
      locks.computeIfPresent(key, (ignored, current) -> current.equals(expiry) ? null : current);
    }
  }
}
