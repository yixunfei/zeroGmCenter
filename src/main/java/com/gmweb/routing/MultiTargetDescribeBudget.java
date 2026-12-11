package com.gmweb.routing;

import com.gmweb.routing.MultiTargetRejection.Code;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * The shared describe deadline and bounded metadata-byte pool (design §1.3 / §1.5).
 *
 * <p>One budget covers every target of the plan. Bytes are the UTF-8 length of the evidence this slice builds
 * locally; they are not driver wire bytes. The overlapping facts stay queryable so the describer can resolve one
 * terminal code per failure site: caller cancellation, then a crossed deadline, then the byte budget, then the
 * ordinary failure (design §2.1). Checks run before and after every external metadata call.</p>
 */
final class MultiTargetDescribeBudget {
  /** Preview describe shares the existing plan-level raw byte ceiling (design §1.3). */
  static final int PREVIEW_RAW_BYTES = 1_000_000;

  private final long deadlineNanos;
  private final int byteLimit;
  private final AtomicBoolean cancelled;
  private int usedBytes;

  MultiTargetDescribeBudget(Duration window, int byteLimit, AtomicBoolean cancelled) {
    if (window == null || window.isNegative() || window.isZero() || byteLimit < 1)
      throw new IllegalArgumentException("describe budget must be positive");
    this.deadlineNanos = System.nanoTime() + window.toNanos();
    this.byteLimit = byteLimit;
    this.cancelled = cancelled == null ? new AtomicBoolean() : cancelled;
  }

  int usedBytes() { return usedBytes; }

  /** Overlapping fact 1 (highest priority): the caller asked to cancel. */
  boolean cancelled() { return cancelled.get(); }

  /** Overlapping fact 2: the shared deadline has been reached. */
  boolean deadlineCrossed() { return System.nanoTime() >= deadlineNanos; }

  /** Whether charging {@code bytes} more would exceed the pool: exactly the limit is admitted, one more byte fails. */
  boolean exceeds(int bytes) { return usedBytes > byteLimit - bytes; }

  /** Records {@code bytes} of locally built evidence. The exceeds/charge split keeps the priority with the caller. */
  void charge(int bytes) { usedBytes += bytes; }

  /**
   * The pre/post-call gate: cancellation outranks a crossed deadline. The byte budget is not part of this gate; its
   * charge site adjudicates it so an overlap with cancellation or the deadline keeps the higher priority. A quiet
   * budget returns without throwing.
   */
  void check() {
    if (cancelled()) throw failure(Code.CANCELLED);
    if (deadlineCrossed()) throw failure(Code.TIMEOUT);
  }

  private static MultiTargetRejection failure(Code code) {
    return MultiTargetRejection.of(code, "", 0, MultiTargetRejection.NO_TARGET_ORDINAL);
  }
}
