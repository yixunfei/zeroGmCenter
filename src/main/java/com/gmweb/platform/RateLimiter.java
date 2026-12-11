package com.gmweb.platform;

import java.time.Duration;
import java.util.Map;

/**
 * Distributed rate limiting and idempotency fast-path (roadmap 4.9).
 *
 * <p>Limits are per tenant and per bucket so one tenant cannot exhaust another tenant's
 * API budget, and a limit breach is reported as retryable rather than as a validation
 * failure.
 */
public interface RateLimiter {
  record Decision(boolean allowed, long remaining, long retryAfterSeconds) {}

  Decision check(String tenantScope, String bucket, int limit, Duration window);

  Decision check(String tenantScope, String bucket, int limit, Duration window, long cost);
}
