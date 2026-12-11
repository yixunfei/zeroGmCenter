package com.gmweb.datasource;

import java.util.List;
import java.util.Locale;

/**
 * H05-MULTI-TARGET-READ-ORDERED / R1 (design r6 §1.2/§3.2): one read-only uniqueness evidence row of one target.
 *
 * <p>A connector that can prove it returns one entry per PRIMARY KEY or UNIQUE constraint actually registered on the
 * physical object; a connector that cannot prove it returns {@code null} or refuses the call. The routing layer treats
 * a missing entry as "no evidence" and rejects the ORDERED request before any row query - it never guesses a primary
 * key, never reads data rows to prove uniqueness and never silently degrades to an unordered read.</p>
 *
 * <p>{@code orderedColumns} keeps the registered index column order (JDBC: {@code SEQ_IN_INDEX}); the admission rule
 * compares the constraint column <em>set</em>, so the order is reporting detail only. {@code nullable} is the column's
 * own nullability: a composite constraint with any nullable member cannot prove a stable key and is refused.</p>
 */
public record UniqueKeyEvidence(String keyName, Kind kind, List<Column> orderedColumns) {
  public UniqueKeyEvidence {
    orderedColumns = List.copyOf(orderedColumns);
  }

  /** PRIMARY KEY is reported as its own kind because the design audits its complete column set as well. */
  public enum Kind {
    PRIMARY, UNIQUE;

    /** Tolerant mapping of a connector-supplied kind token; unknown tokens are never treated as unique evidence. */
    public static Kind of(String token) {
      if (token == null) return null;
      String normalized = token.trim().toUpperCase(Locale.ROOT);
      if (normalized.contains("PRIMARY")) return PRIMARY;
      if (normalized.contains("UNIQUE")) return UNIQUE;
      return null;
    }
  }

  /** One member of a unique constraint: physical column name and that column's nullability. */
  public record Column(String name, boolean nullable) {}
}
