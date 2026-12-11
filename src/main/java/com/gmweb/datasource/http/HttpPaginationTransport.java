package com.gmweb.datasource.http;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.gmweb.datasource.PaginationBudgetFailure;
import com.gmweb.remote.RemoteHttpClient;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Duration;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import reactor.core.publisher.Mono;

/**
 * The one shared transport collaborator of both pagination cursors (H03-HTTP-OFFSET-DESIGN-D05
 * §6): request retries with the full per-request policy review, the request/byte budgets, the
 * shared wall-clock deadline, cancellable subscription establishment, and the commit/close
 * synchronization that linearizes protocol commits against close. The page cursor
 * ({@link HttpPaginationCursor}) and the offset cursor ({@link HttpOffsetCursor}) keep only their
 * own window arithmetic, response parsing and end proof; neither duplicates any part of this
 * state machine.
 *
 * <p>Integrity rules (inherited unchanged from the accepted page behavior): the optional guard —
 * the full execution-policy review wired by the factory — runs before every actual request, the
 * first send of a page and every bounded retry alike, so authorization, configuration version,
 * mapping and field policy are re-checked each time a request is about to leave. The byte budget
 * counts every actually received response body — success, 429 and 5xx alike — exactly once, so an
 * oversized error response fails immediately instead of being retried. Bounded retries apply to
 * side-effect-free GETs only: 429 honors a capped Retry-After, 5xx uses a fixed short delay,
 * authentication failures never retry.
 *
 * <p>Shared wall-clock deadline (H03-EXPORT-DURATION-01): the registered {@code maxDurationMs}
 * is one hard deadline for the whole read. No request is prepared or subscribed past the deadline
 * (preparation that cannot be interrupted is re-checked the moment it returns), every request
 * wait and every retry backoff is capped by the remaining budget, and a response that arrives or
 * is processed after the deadline is never absorbed, retried or confirmed as the end — the commit
 * gate re-checks the deadline before any state is written, so a late final window fails the read
 * instead of being promoted to success while rows committed inside the budget stay deliverable
 * historical batches.
 *
 * <p>Commit/close synchronization (§6.4): {@link #admitCommit} is the single commit entry and
 * runs, inside one commit gate, the fixed sequence closed → deadline → row budget (authoritative,
 * against the committer's bound {@code maxRows}) → duplicate fingerprint → one-shot apply; any
 * failed step leaves zero new state. {@link #close} is the fixed sequence CAS → wake the backoff
 * latch → clear the undelivered buffer inside the same commit gate → cancel the in-flight request
 * under the subscription gate. Both gates are leaf locks and never nested; neither ever holds
 * network, parsing, blocking I/O or caller code, so a close never waits for a reader. A close
 * that wins before the gate rejects the pending commit; a commit that wins first is fully applied
 * and only its undelivered buffer is cleared — delivered historical batches are never revoked.
 *
 * <p>Subscription admission (H03-CANCEL-01): the possibly slow URL/DNS preparation runs outside
 * the gate; the terminal-state re-check, the actual GET subscription and the in-flight handle
 * installation happen atomically inside the short subscription gate, while {@code close} scans
 * and cancels the handle under the same gate. A closed transport therefore never reaches another
 * request subscription, and a subscription that entered the gate first is always visible to (and
 * cancelled by) the close.
 */
final class HttpPaginationTransport {
  private static final ObjectMapper JSON = new ObjectMapper();
  /**
   * Exact-numeric parser used only for numeric echoes (H03-EXPORT-ECHO-01): floating-point tokens
   * stay BigDecimal, so the raw JSON text of the echo keeps its full precision and a
   * high-precision neighbour of the requested number can never be rounded onto it before the
   * comparison. Data rows keep the default mapper's Number representation — only the echo is
   * parsed exactly, so field inference, mapping and CSV serialization are untouched.
   */
  private static final ObjectMapper ECHO_JSON =
      new ObjectMapper().enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS);
  private static final int MAX_RATE_LIMIT_RETRIES = 3;
  private static final int MAX_SERVER_ERROR_RETRIES = 2;
  private static final long RETRY_AFTER_CAP_SECONDS = 30;
  private static final long RETRY_AFTER_DEFAULT_SECONDS = 1;
  private static final long SERVER_ERROR_RETRY_DELAY_MS = 200;

  private final RemoteHttpClient http;
  private final String urlPrefix;
  private final Map<String, String> headers;
  private final Duration pageTimeout;
  private final Runnable guard;
  private final long maxRequests;
  private final long maxBytes;
  private final Clock clock;
  private final long deadlineMs;
  private final AtomicBoolean closed = new AtomicBoolean();
  /**
   * Released by {@link #close} so a reader parked in a retry backoff wakes immediately instead of
   * sleeping out the full Retry-After delay; a closed transport must never reach another
   * subscription.
   */
  private final CountDownLatch closedSignal = new CountDownLatch(1);
  /**
   * Short admission gate for subscription establishment (H03-CANCEL-01): it orders the
   * terminal-state admission check, the actual GET subscription and the in-flight handle
   * installation against {@link #close}'s cancellation scan. It never wraps the slow URL/DNS
   * preparation, the remote read or {@code next()}, so a close never waits for a request — it
   * only holds the gate for one reference read.
   */
  private final Object subscriptionGate = new Object();
  /**
   * The single commit gate (§6.3.3): serializes {@link #admitCommit}'s five-step commit body
   * against {@link #close}'s buffer clear. A leaf lock — never held while acquiring the
   * subscription gate or any other lock, never wrapping network, parsing or caller code.
   */
  private final Object commitGate = new Object();
  /**
   * Cancellation handle for the in-flight request. Installed inside the admission gate together
   * with the subscription, so {@code close} either observes it under the same gate and cancels it
   * — completing the future and freeing the reader blocked on the slow request — or the reader
   * aborts before subscribing because the terminal state was already set. The reader is the only
   * writer, so a plain volatile reference is enough.
   */
  private volatile CompletableFuture<RemoteHttpClient.ControlledGet> inFlight;
  private int requests;
  private long bytesRead;

  HttpPaginationTransport(
      RemoteHttpClient http,
      String urlPrefix,
      Map<String, String> headers,
      Duration pageTimeout,
      Runnable guard,
      long maxRequests,
      long maxBytes,
      long maxDurationMs) {
    this(http, urlPrefix, headers, pageTimeout, guard, maxRequests, maxBytes, maxDurationMs, Clock.systemUTC());
  }

  HttpPaginationTransport(
      RemoteHttpClient http,
      String urlPrefix,
      Map<String, String> headers,
      Duration pageTimeout,
      Runnable guard,
      long maxRequests,
      long maxBytes,
      long maxDurationMs,
      Clock clock) {
    this.http = http;
    this.urlPrefix = urlPrefix;
    this.headers = Map.copyOf(headers);
    this.pageTimeout = pageTimeout;
    this.guard = guard;
    this.maxRequests = maxRequests;
    this.maxBytes = maxBytes;
    this.clock = clock;
    this.deadlineMs = clock.millis() + maxDurationMs;
  }

  /** Builds the request URL from the registered prefix plus the cursor's registered query. */
  String urlFor(String query) {
    return query.isEmpty() ? urlPrefix : urlPrefix + "?" + query;
  }

  /** Creates the one committer of the calling cursor, bound to the registered row budget. */
  HttpCursorCommitter newCommitter(long maxRows) {
    return new HttpCursorCommitter(maxRows);
  }

  /**
   * The full retry loop for one request (§6.3.3): at every loop top — the first send and every
   * retry — the cursor stays active, the complete policy guard runs, the request budget is
   * re-checked and the shared deadline re-verified; the response is then received through the
   * cancellable two-phase request, byte-counted exactly once (all states) and dispatched by
   * status (429 bounded with capped Retry-After, 5xx bounded with a fixed short delay,
   * authentication failures never retried).
   */
  RemoteHttpClient.ControlledGet fetch(String url) {
    int rateLimitRetries = 0;
    int serverErrorRetries = 0;
    while (true) {
      requireActive();
      runPolicyGuard(); // full policy review before the first send of this request AND every retry
      if (requests >= maxRequests)
        throw new PaginationBudgetFailure("超过总请求数预算，连续读取终止；可调整登记预算或缩小范围后重试");
      checkDeadline(); // no request — first send or retry — may leave after the shared deadline
      requests++;
      RemoteHttpClient.ControlledGet response = requestOnce(url);
      if (closed.get()) throw new IllegalStateException("查询已取消"); // close racing the response wins: never publish
      countBytes(response.body()); // every received body — success or error — counts exactly once
      checkDeadline(); // a late response is never retried, absorbed or confirmed as the end
      if (response.status() >= 200 && response.status() < 300) return response;
      if (response.status() == 429) {
        if (++rateLimitRetries > MAX_RATE_LIMIT_RETRIES)
          throw new IllegalArgumentException("API 限流（HTTP 429），有限重试次数已用尽");
        sleepBoundedByBudget(retryAfterMs(response.retryAfter()));
      } else if (response.status() >= 500) {
        if (++serverErrorRetries > MAX_SERVER_ERROR_RETRIES)
          throw new IllegalArgumentException("远端服务暂时不可用（HTTP " + response.status() + "）");
        sleepBoundedByBudget(SERVER_ERROR_RETRY_DELAY_MS);
      } else if (response.status() == 401 || response.status() == 403) {
        throw new IllegalArgumentException(
            "API 认证失败或授权被拒绝（HTTP " + response.status() + "），认证失败不重试");
      } else {
        throw new IllegalArgumentException("API 请求被拒绝（HTTP " + response.status() + "）");
      }
    }
  }

  /**
   * The short commit gate — the single entry for committing protocol state (§6.3.3). Inside one
   * {@code commitGate} the fixed five steps run in order and only in order: ① closed rejects the
   * commit (a close that won the race leaves zero new state); ② the shared deadline re-check
   * rejects a response whose processing crossed the budget; ③ the row budget is authoritatively
   * re-checked against the committer's bound {@code maxRows}; ④ a duplicate window fingerprint
   * is rejected with zero set mutation; ⑤ the pending commit is applied in one shot — from here
   * on there is no failing step. The gate body is fixed transport code: no network, no DNS, no
   * backoff, no blocking I/O, no parsing, no lock acquisition and no caller code — the pending
   * candidate was fully prepared outside.
   */
  void admitCommit(HttpCursorCommitter commit, HttpPendingCommit pending) {
    synchronized (commitGate) {
      if (closed.get()) throw new IllegalStateException("查询会话已关闭，请重新运行");
      checkDeadline();
      if (commit.rowsRead() + pending.newRows() > commit.maxRows())
        throw new PaginationBudgetFailure("超过总行数预算，连续读取终止；可调整登记预算或缩小范围后重试");
      if (!commit.recordFingerprint(pending.fingerprint()))
        throw new IllegalArgumentException("检测到重复页面，分页未前进");
      commit.apply(pending);
    }
  }

  /** Requests used so far; diagnostics and tests only — budget pre-checks live in {@link #fetch}. */
  int requestsUsed() {
    return requests;
  }

  void requireActive() {
    if (closed.get()) throw new IllegalStateException("查询会话已关闭，请重新运行");
    if (Thread.currentThread().isInterrupted()) throw new IllegalStateException("查询已取消");
  }

  /**
   * Hard-deadline boundary check (H03-EXPORT-DURATION-01): from this point on — a request send, a
   * retry, a commit, an end-marker confirmation — nothing may happen past the shared wall-clock
   * budget of the whole read. The failure keeps the trusted budget reason.
   */
  void checkDeadline() {
    if (remainingMs() <= 0) throw durationBudgetFailure();
  }

  /**
   * Idempotent terminal close that never waits for the reader (§6.3.3 fixed order): ① atomically
   * mark closed (the loser returns at once); ② release the backoff latch so a parked reader wakes
   * immediately; ③ clear the undelivered protocol buffer inside the same commit gate that
   * serializes commits — a commit that won the race keeps its rows read and end proof, only the
   * undelivered buffer is dropped; ④ read and cancel the in-flight request under the subscription
   * gate. Neither gate is held while acquiring the other, and no step blocks on the reader.
   */
  void close(HttpCursorCommitter commit) {
    if (!closed.compareAndSet(false, true)) return;
    closedSignal.countDown(); // wake a reader parked in retry backoff; never blocks, never locks
    synchronized (commitGate) {
      commit.clearUncommittedBuffer();
    }
    CompletableFuture<RemoteHttpClient.ControlledGet> current;
    synchronized (subscriptionGate) {
      current = inFlight; // one reference read: happens-before with any in-gate installation
    }
    if (current != null) current.cancel(true); // a no-op once the request already completed
  }

  /** The complete per-request policy review; a null guard means the caller owns re-validation. */
  private void runPolicyGuard() {
    if (guard != null) guard.run();
  }

  /**
   * One blocking GET through a cancellable future instead of an uncancellable {@code block()}.
   * Ordered in two phases: the possibly slow preparation (URL policy validation, DNS) runs first
   * and creates no subscription, then {@link #subscribeOrAbort} atomically admits the request
   * against the terminal state, subscribes and installs the handle inside the short gate — so a
   * close that completes during preparation can never lead to a new GET exchange. The wait is
   * bounded by both the per-request page timeout and the remaining shared wall-clock budget: when
   * the shared deadline cuts the wait short the read fails with the trusted budget reason, while
   * a page timeout that elapses first keeps its own distinct response-timeout semantics.
   */
  private RemoteHttpClient.ControlledGet requestOnce(String url) {
    requireActive(); // fast-path rejection before any preparation work
    Mono<RemoteHttpClient.ControlledGet> prepared =
        http.getControlled(url, headers, pageTimeout); // slow preparation, outside the gate
    CompletableFuture<RemoteHttpClient.ControlledGet> future = subscribeOrAbort(prepared);
    long waitMillis = Math.min(Math.max(remainingMs(), 0), pageTimeout.toMillis());
    try {
      return future.get(waitMillis, TimeUnit.MILLISECONDS);
    } catch (TimeoutException waited) {
      future.cancel(true);
      // A wait bounded by the remaining shared budget that timed out means the deadline arrived:
      // report the trusted budget breach deterministically, without re-reading the (racy) clock.
      if (waitMillis < pageTimeout.toMillis()) throw durationBudgetFailure();
      throw requestFailure(waited); // otherwise the per-request page timeout elapsed first
    } catch (CancellationException cancelled) {
      throw new IllegalStateException("查询已取消");
    } catch (ExecutionException failure) {
      checkDeadline(); // a deadline crossed while the request failed is reported as the budget breach
      throw requestFailure(failure.getCause() instanceof Exception cause ? cause : failure);
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      future.cancel(true);
      throw new IllegalStateException("查询已取消");
    }
  }

  /**
   * Subscription admission: inside one short critical section the terminal state is re-checked,
   * the prepared Mono is subscribed (the only subscription-creating call of this transport) and
   * the cancellation handle is installed. A close that completed earlier aborts the request here
   * before any subscription exists; a close that starts later sees the installed handle under the
   * same gate and cancels it. Preparation itself is never interrupted (external DNS work cannot
   * be cancelled), but the moment it returns the remaining shared budget is re-checked — a
   * preparation that returns past the deadline never subscribes and never publishes a late
   * result. The residual post-gate re-check keeps the fail-fast behaviour when the terminal state
   * arrives between admission and the wait, in addition to the close's own cancellation scan.
   */
  private CompletableFuture<RemoteHttpClient.ControlledGet> subscribeOrAbort(
      Mono<RemoteHttpClient.ControlledGet> prepared) {
    CompletableFuture<RemoteHttpClient.ControlledGet> future;
    synchronized (subscriptionGate) {
      if (closed.get()) throw new IllegalStateException("查询会话已关闭，请重新运行");
      checkDeadline(); // preparation returned past the deadline: never subscribe past it
      future = prepared.toFuture();
      inFlight = future;
    }
    if (closed.get()) { // close landed just after the gate: dispose before waiting
      future.cancel(true);
      throw new IllegalStateException("查询会话已关闭，请重新运行");
    }
    return future;
  }

  private RuntimeException requestFailure(Throwable failure) {
    for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
      if (cause instanceof TimeoutException) return new IllegalArgumentException("API 响应超时，请检查连接超时设置");
      if (cause instanceof InterruptedException) {
        Thread.currentThread().interrupt();
        return new IllegalStateException("查询已取消");
      }
    }
    return new IllegalArgumentException("API 页面请求失败（网络或服务错误）");
  }

  /** Remaining wall-clock budget of the shared deadline; zero or negative once the budget is spent. */
  private long remainingMs() {
    return deadlineMs - clock.millis();
  }

  private static PaginationBudgetFailure durationBudgetFailure() {
    return new PaginationBudgetFailure("超过总耗时预算，连续读取终止；可调整登记预算或缩小范围后重试");
  }

  /**
   * Counts one received response body toward the total byte budget (H03-EXPORT-BYTES-01): every
   * actually received response — success, 429, 5xx or any other status — counts exactly once, so
   * an oversized error body fails immediately instead of being retried, and error bodies cannot
   * be dropped to evade the budget.
   */
  private void countBytes(byte[] body) {
    bytesRead += body.length;
    if (bytesRead > maxBytes)
      throw new PaginationBudgetFailure("超过总字节数预算，连续读取终止；可调整登记预算或缩小范围后重试");
  }

  /**
   * Retry backoff capped by the remaining shared budget: the reader never parks past the deadline
   * waiting to retry. When the wait consumes the remaining budget, fail before the next attempt
   * even if the wall clock has not advanced by the interval reported by the timed wait.
   */
  private void sleepBoundedByBudget(long millis) {
    long remaining = remainingMs();
    sleep(Math.min(millis, remaining));
    if (millis >= remaining) {
      requireActive();
      throw durationBudgetFailure();
    }
  }

  /**
   * Cancellable backoff wait: a concurrent close releases the waiter at once via the latch, an
   * interrupt interrupts it, and a finished close is honoured even for a zero-length delay — a
   * closed transport must never reach another request subscription.
   */
  private void sleep(long millis) {
    if (millis <= 0) {
      if (closed.get()) throw new IllegalStateException("查询已取消");
      return;
    }
    try {
      boolean wokenByClose = closedSignal.await(millis, TimeUnit.MILLISECONDS);
      if (wokenByClose || closed.get()) throw new IllegalStateException("查询已取消");
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException("查询已取消");
    }
  }

  /** Respects an optional Retry-After header in seconds with a hard cap; defaults when absent or invalid. */
  static long retryAfterMs(String header) {
    long seconds = RETRY_AFTER_DEFAULT_SECONDS;
    if (header != null) {
      try {
        seconds = Math.max(0, Long.parseLong(header.trim()));
      } catch (NumberFormatException ignored) {
        /* fall back to the default delay */
      }
    }
    return Math.min(seconds, RETRY_AFTER_CAP_SECONDS) * 1000;
  }

  /**
   * Lossless, overflow-free numeric-echo equality (H03-EXPORT-ECHO-01), shared by the page echo
   * and the offset echo. The echo must be a number whose exact mathematical value equals the
   * requested integer. Integral numbers are compared without narrowing; decimal or
   * scientific-notation echoes whose value is exactly integral ({@code 1.0}, {@code 1e0}) are
   * accepted as legal integer echoes; fractional values ({@code 1.5}), out-of-range integers
   * ({@code 4294967297}), magnitudes beyond the integer range, NaN, ±∞ and non-numbers are
   * rejected. No double/int rounding ever maps a non-equal value onto the requested number.
   */
  static boolean integralEchoMatches(Object echo, long expected) {
    if (!(echo instanceof Number number)) return false;
    if (number instanceof Double value)
      return !value.isNaN() && !value.isInfinite()
          && BigDecimal.valueOf(value).compareTo(BigDecimal.valueOf(expected)) == 0;
    if (number instanceof Float value)
      return !value.isNaN() && !value.isInfinite()
          && BigDecimal.valueOf(value).compareTo(BigDecimal.valueOf(expected)) == 0;
    if (number instanceof BigDecimal value) return value.compareTo(BigDecimal.valueOf(expected)) == 0;
    if (number instanceof BigInteger value) {
      try {
        return value.longValueExact() == expected;
      } catch (ArithmeticException outOfRange) {
        return false;
      }
    }
    return number.longValue() == expected; // Integer, Long, Short, Byte: longValue is lossless
  }

  /** Content fingerprint of one raw items array, used for duplicate-window detection in the gate. */
  static String fingerprint(List<?> items) {
    try {
      byte[] digest =
          MessageDigest.getInstance("SHA-256").digest(JSON.writeValueAsBytes(items));
      return HexFormat.of().formatHex(digest);
    } catch (Exception e) {
      throw new IllegalStateException("无法计算页面指纹", e);
    }
  }

  /** Exact-numeric re-read of a raw response body for echo verification (H03-EXPORT-ECHO-01). */
  static Object parseExactJson(byte[] body) {
    try {
      return ECHO_JSON.readValue(body, Object.class);
    } catch (Exception invalid) {
      throw new IllegalArgumentException("API 响应不是有效的 JSON");
    }
  }

  /** Default-mapper parse of a raw response body for data rows. */
  static Object parseJson(byte[] body) {
    try {
      return JSON.readValue(body, Object.class);
    } catch (Exception invalid) {
      throw new IllegalArgumentException("API 响应不是有效的 JSON");
    }
  }
}
