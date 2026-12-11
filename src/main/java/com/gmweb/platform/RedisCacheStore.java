package com.gmweb.platform;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.Optional;
import java.util.UUID;

/**
 * Redis-backed cache. This is what makes session revocation, rate limits and locks
 * effective across more than one application instance (roadmap 4.9 / OPS-001).
 */
@Component
@ConditionalOnProperty(name = "app.platform.redis.enabled", havingValue = "true")
public class RedisCacheStore implements CacheStore {
  private final StringRedisTemplate redis;

  public RedisCacheStore(StringRedisTemplate redis) {
    this.redis = redis;
  }

  @Override
  public Optional<String> get(String key) {
    return Optional.ofNullable(redis.opsForValue().get(key));
  }

  @Override
  public void put(String key, String value, Duration ttl) {
    if (ttl == null) redis.opsForValue().set(key, value);
    else redis.opsForValue().set(key, value, ttl);
  }

  @Override
  public void evict(String key) {
    redis.delete(key);
  }

  @Override
  public long increment(String key, long delta, Duration ttl) {
    Long value = redis.opsForValue().increment(key, delta);
    if (ttl != null && value != null && value == delta) redis.expire(key, ttl);
    return value == null ? delta : value;
  }

  @Override
  public Optional<LockHandle> lock(String key, Duration lease) {
    String token = UUID.randomUUID().toString();
    Duration effective = lease == null ? Duration.ofSeconds(60) : lease;
    Boolean acquired = redis.opsForValue().setIfAbsent(key, token, effective);
    if (!Boolean.TRUE.equals(acquired)) return Optional.empty();
    return Optional.of(new Handle(key, token, redis));
  }

  @Override
  public boolean isDistributed() {
    return true;
  }

  private record Handle(String key, String token, StringRedisTemplate redis) implements LockHandle {
    @Override
    public void close() {
      // Compare-and-delete via Lua so a lease that expired and was re-taken by another
      // holder is never released accidentally.
      redis.execute(new org.springframework.data.redis.core.script.DefaultRedisScript<>(
          "if redis.call('get', KEYS[1]) == ARGV[1] then return redis.call('del', KEYS[1]) else return 0 end",
          Long.class), java.util.List.of(key), token);
    }
  }
}
