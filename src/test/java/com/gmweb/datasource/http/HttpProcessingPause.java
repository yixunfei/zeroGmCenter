package com.gmweb.datasource.http;

import java.util.concurrent.atomic.AtomicInteger;
import org.mockito.ArgumentMatchers;
import org.mockito.MockedStatic;
import org.mockito.Mockito;

/**
 * Cross-package test fixture (H03-EXPORT-DURATION-01): deterministically pauses the pagination
 * cursor's response processing at a chosen point, modelling a slow metadata pass or a thread the
 * scheduler removed while a response was already being handled — the shared wall-clock deadline
 * is then crossed inside processing, not by the network. The pause is injected around the
 * package-private {@link HttpResponses} helpers, so no production code carries a test hook;
 * while the fixture is open, every unstubbed helper runs for real. Scope it with
 * try-with-resources around the code under test (the pause affects the calling thread only).
 */
public final class HttpProcessingPause implements AutoCloseable {
  private final MockedStatic<HttpResponses> responses;

  private HttpProcessingPause(MockedStatic<HttpResponses> responses) {
    this.responses = responses;
  }

  /**
   * Pauses processing of the {@code responseNumber}-th page (1-based) at its end-marker
   * resolution — after the response arrived, before any of its rows or its end confirmation are
   * committed. {@code hasNextField} is the registered end-marker field path, so the hook fires
   * exactly once per absorbed page.
   */
  public static HttpProcessingPause onEndMarkerResolution(
      int responseNumber, String hasNextField, long delayMillis) {
    AtomicInteger seen = new AtomicInteger();
    MockedStatic<HttpResponses> responses =
        Mockito.mockStatic(HttpResponses.class, Mockito.CALLS_REAL_METHODS);
    responses.when(() -> HttpResponses.resolve(ArgumentMatchers.any(), ArgumentMatchers.eq(hasNextField)))
        .thenAnswer(call -> {
          if (seen.incrementAndGet() == responseNumber) Thread.sleep(delayMillis);
          return call.callRealMethod();
        });
    return new HttpProcessingPause(responses);
  }

  /**
   * Event-controlled twin of {@link #onEndMarkerResolution(int, String, long)}
   * (H03-CURSOR-TIMING-01 R2): the {@code responseNumber}-th end-marker resolution parks on the
   * given {@link PageGate} instead of a fixed sleep. The orchestrating thread observes the
   * arrival, completes the action under test (e.g. {@code close()}) and only then releases the
   * gate — a deterministic entered → close-completed → resumed ordering with no sleep standing
   * in for the timing proof. The fixed-delay variant remains for genuinely elapsed-budget
   * crossing tests.
   */
  public static HttpProcessingPause onEndMarkerResolution(
      int responseNumber, String hasNextField, PageGate gate) {
    AtomicInteger seen = new AtomicInteger();
    MockedStatic<HttpResponses> responses =
        Mockito.mockStatic(HttpResponses.class, Mockito.CALLS_REAL_METHODS);
    responses.when(() -> HttpResponses.resolve(ArgumentMatchers.any(), ArgumentMatchers.eq(hasNextField)))
        .thenAnswer(call -> {
          if (seen.incrementAndGet() == responseNumber)
            gate.park("end-marker-resolution-" + responseNumber);
          return call.callRealMethod();
        });
    return new HttpProcessingPause(responses);
  }

  /** Pauses the first page's field inference, exactly like the V02 review counterexample. */
  public static HttpProcessingPause insideFieldInference(long delayMillis) {
    MockedStatic<HttpResponses> responses =
        Mockito.mockStatic(HttpResponses.class, Mockito.CALLS_REAL_METHODS);
    responses.when(() -> HttpResponses.describe(ArgumentMatchers.anyList()))
        .thenAnswer(call -> {
          Thread.sleep(delayMillis);
          return call.callRealMethod();
        });
    return new HttpProcessingPause(responses);
  }

  @Override
  public void close() {
    responses.close();
  }
}
