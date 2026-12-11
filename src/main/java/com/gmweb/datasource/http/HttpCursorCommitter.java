package com.gmweb.datasource.http;

import com.gmweb.datasource.DataContract.Field;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.Set;
import java.util.concurrent.ConcurrentLinkedQueue;

/**
 * The single state container of one cursor's protocol commits (H03-HTTP-OFFSET-DESIGN-D05 §6.3.1).
 * Created per cursor by {@link HttpPaginationTransport#newCommitter(long)} and bound there to an
 * immutable {@code maxRows}; the cursor holds its own committer for the whole read and the state
 * never migrates.
 *
 * <p>Ownership is closed at compile time: {@code rowsRead}, {@code buffer}, {@code seenPages},
 * {@code fields} and {@code endConfirmed} are written only inside the transport's commit gate —
 * {@code recordFingerprint} and {@code apply} run only from {@code admitCommit}, and {@code
 * clearUncommittedBuffer} only from {@code close(HttpCursorCommitter)}. Cursors consume the
 * outside-gate read-only API ({@code rowsRead}, {@code hasEnded}, {@code fieldsOrNull}, {@code
 * bufferedRows}) and never write protocol state themselves; the observation API at the bottom
 * exists for the R41–R44 latch tests and diagnostics only, never for production paths.
 */
final class HttpCursorCommitter {
  private final long maxRows;
  private volatile long rowsRead;
  private final Queue<Map<String, Object>> buffer = new ConcurrentLinkedQueue<>();
  /** Guarded by the transport's commit gate; read via the observation API in tests only. */
  private final Set<String> seenPages = new HashSet<>();
  private volatile List<Field> fields;
  private volatile boolean endConfirmed;

  HttpCursorCommitter(long maxRows) {
    this.maxRows = maxRows;
  }

  // ---------------------------------------------------------------- outside-gate read-only API

  /** Registered row budget bound to this cursor at construction; never changes. */
  long maxRows() {
    return maxRows;
  }

  long rowsRead() {
    return rowsRead;
  }

  boolean hasEnded() {
    return endConfirmed;
  }

  /** Inferred fields, or null before the first committed window; the cursor maps null to empty. */
  List<Field> fieldsOrNull() {
    return fields;
  }

  /**
   * Delivery buffer reference; only the reader thread polls (an empty check plus a poll is its
   * whole consumption protocol). Add and clear happen inside the transport's commit gate.
   */
  Queue<Map<String, Object>> bufferedRows() {
    return buffer;
  }

  // ------------------------------------------- inside-gate writes (transport only)

  /** {@code Set.add} semantics: a new fingerprint returns true; a duplicate returns false. */
  boolean recordFingerprint(String fingerprint) {
    return seenPages.add(fingerprint);
  }

  /**
   * One-shot commit of all five state classes. Pure in-memory writes over data already copied
   * into the immutable {@link HttpPendingCommit} (windows are bounded by the registered page
   * size), so no step here can fail in the supported failure model.
   */
  void apply(HttpPendingCommit pending) {
    if (fields == null) fields = pending.candidateFields();
    rowsRead += pending.newRows();
    buffer.addAll(pending.rows());
    if (pending.finalWindow()) endConfirmed = true;
  }

  /** Drops rows committed but not yet delivered; called by close inside the commit gate. */
  void clearUncommittedBuffer() {
    buffer.clear();
  }

  // ------------------------------------------------ read-only observation (R41–R44)

  long committedRowCount() {
    return rowsRead;
  }

  int bufferedRowCount() {
    return buffer.size();
  }

  boolean endMarkerConfirmed() {
    return endConfirmed;
  }

  int seenFingerprintCount() {
    return seenPages.size();
  }

  List<Field> inferredFieldsOrNull() {
    return fields;
  }
}
