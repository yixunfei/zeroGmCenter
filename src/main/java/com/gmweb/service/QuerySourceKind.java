package com.gmweb.service;

import java.util.Locale;
import java.util.Objects;

/**
 * Execution family of a query definition.
 *
 * <p>The parse rule is the pre-existing dispatch: only {@code SQL_READONLY} and {@code HTTP_JSON}
 * are external (case-insensitive); every other non-null value runs on the JPA path. Null is not a
 * supported persisted value ({@code query_definitions.source_kind} is NOT NULL), so it is rejected
 * instead of being silently treated as JPA.
 */
public enum QuerySourceKind {
  JPA,
  SQL_READONLY,
  HTTP_JSON;

  public static QuerySourceKind parse(String raw) {
    String normalized =
        Objects.requireNonNull(raw, "Query source kind is required").toUpperCase(Locale.ROOT);
    return switch (normalized) {
      case "SQL_READONLY" -> SQL_READONLY;
      case "HTTP_JSON" -> HTTP_JSON;
      default -> JPA;
    };
  }

  public boolean external() {
    return this != JPA;
  }
}
