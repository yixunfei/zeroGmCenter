package com.gmweb.datasource.jdbc;

import com.gmweb.datasource.VerifiedCursorException;

/**
 * H05-VERIFIED-CURSOR-GUARD-01: the typed dispatch-fact channel for guard-refusal exits.
 *
 * <p>A guard refusal keeps the guard exception's identity, message and cause exactly as the
 * caller threw it — never {@code initCause}, never a re-wrap, never a walk of the cause chain —
 * because the guard carries the upper layer's cancellation/deadline semantics. Whatever cause
 * shape the refusal has (its own cause, an explicitly {@code null} cause, a reused instance
 * thrown across opens), the scheduler still needs the true zero/one {@code executeQuery} fact of
 * the current open. That fact rides as a suppressed {@link VerifiedCursorException}:
 * {@code rowQueryDispatched()} is the authoritative fact, the reason marks the coarsest phase the
 * open reached ({@code OPEN_FAILED} = refused before the row query, {@code DISPATCH_FAILED} =
 * after it) and the message is the fixed sanitized sentence — never SQL, physical object or
 * field names, values or credentials. A reused refusal accumulates one marker per open; the most
 * recently appended marker is the current open's fact. The suppression is an internal fact
 * channel, never the caller-visible classification: the guard exception itself stays the failure.
 */
final class VerifiedCursorFacts {
  private VerifiedCursorFacts() {}

  static void attach(Throwable guardFailure, VerifiedCursorException fact) {
    guardFailure.addSuppressed(fact);
  }
}
