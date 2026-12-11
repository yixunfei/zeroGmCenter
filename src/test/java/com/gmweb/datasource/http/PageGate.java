package com.gmweb.datasource.http;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * Deterministic entered/release gate with an auditable event log
 * (H03-CURSOR-TIMING-01, fix round R2). The parked party calls {@link #park(String)} once it has
 * reached the exact point under test — the server received a page request, or the reader reached
 * the end-marker resolution — and then blocks. The orchestrating thread observes the arrival
 * through {@link #awaitArrived(long)}, performs the action whose ordering is being proven (close,
 * user cancel) and only then calls {@link #release()}. This establishes the happens-before chain
 * entered → action completed → released, so no fixed sleep, enlarged delay or thread-state
 * polling stands in for the ordering, and the parked party can never proceed before the action
 * finished.
 *
 * <p>The event log records every causally ordered transition and is asserted by the tests, so a
 * regression that reorders the gate shows up as a wrong sequence, not a flaky timing window. All
 * waits are bounded: an unreleased park or an unobserved arrival fails the test explicitly
 * instead of hanging it.
 */
public final class PageGate {
  private static final long PARK_BOUND_MS = 60_000;
  private final CountDownLatch arrived = new CountDownLatch(1);
  private final CountDownLatch release = new CountDownLatch(1);
  private final List<String> events = new CopyOnWriteArrayList<>();

  /**
   * The parked party arrives, publishes the event and blocks until {@link #release()}. The bound
   * keeps a forgotten release (e.g. an assertion failed before the finally block) from hanging
   * the build forever.
   */
  public void park(String event) throws InterruptedException {
    events.add(event);
    arrived.countDown();
    if (!release.await(PARK_BOUND_MS, TimeUnit.MILLISECONDS))
      throw new IllegalStateException("测试事件门在 " + PARK_BOUND_MS + "ms 内未被释放");
    events.add(event + "-resumed");
  }

  /** Waits (bounded) until the parked party arrived; the caller acts only after this returns true. */
  public boolean awaitArrived(long timeoutMs) throws InterruptedException {
    return arrived.await(timeoutMs, TimeUnit.MILLISECONDS);
  }

  /**
   * Releases the parked party. Idempotent on purpose: a test's finally block may release again
   * after the happy path already did, so a failed assertion never leaves the parked thread stuck.
   */
  public void release() {
    events.add("release");
    release.countDown();
  }

  /** Stamps an orchestrating-thread action into the log between arrival and release. */
  public void observe(String event) {
    events.add(event);
  }

  /** Auditable event order; every entry is causally after its predecessor. */
  public List<String> events() {
    return List.copyOf(events);
  }
}
