package com.gmweb.datasource.http;

import com.gmweb.datasource.DataContract.Field;
import java.util.List;
import java.util.Map;

/**
 * Immutable commit candidate prepared entirely outside the commit gate (H03-HTTP-OFFSET-DESIGN-D05
 * §6.3.2). Response parsing, row conversion, fingerprint computation and candidate-field inference
 * only touch local variables and this record; nothing here writes any cursor protocol state. The
 * transport's {@code admitCommit(HttpCursorCommitter, HttpPendingCommit)} re-checks closed,
 * deadline, row budget and duplicate fingerprint inside the gate and then applies all five state
 * classes in one shot — a candidate rejected by any gate step leaves zero new state behind.
 *
 * @param newRows number of rows this window adds (never negative; 0 for a legal empty final window)
 * @param fingerprint content fingerprint of the raw items array, used for duplicate-window
 *     detection inside the gate
 * @param candidateFields field inference of this window's rows; committed only while the cursor
 *     has not inferred fields yet
 * @param rows converted data rows, defensively copied here so later mutation cannot alter a commit
 * @param finalWindow true when the response's explicit end marker confirmed the read is complete
 */
record HttpPendingCommit(
    long newRows,
    String fingerprint,
    List<Field> candidateFields,
    List<Map<String, Object>> rows,
    boolean finalWindow) {
  HttpPendingCommit {
    rows = List.copyOf(rows);
    candidateFields = candidateFields == null ? List.of() : List.copyOf(candidateFields);
  }
}
