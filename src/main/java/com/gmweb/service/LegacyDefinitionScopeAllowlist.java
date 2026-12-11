package com.gmweb.service;

import java.util.Arrays;
import java.util.Objects;

/**
 * Scope allowlist stored on a query definition, preserved as raw CSV.
 *
 * <p>Semantics are byte-for-byte those of the previous private predicate: null/blank means
 * unrestricted, a non-blank list with a null scope value rejects, and a listed value matches only
 * after {@code trim()} when its {@code String.valueOf} form is exactly equal. In particular
 * {@code "010"} does not match {@code 10}; parsing the CSV into numbers would widen access.
 */
public record LegacyDefinitionScopeAllowlist(
    String gameIds, String environmentIds, String zoneIds) {

  public boolean permits(LegacyArtifactScope scope) {
    Objects.requireNonNull(scope, "scope is required");
    return contains(gameIds, scope.gameId())
        && contains(environmentIds, scope.environmentId())
        && contains(zoneIds, scope.zoneId());
  }

  private static boolean contains(String csv, Long value) {
    if (csv == null || csv.isBlank()) return true;
    if (value == null) return false;
    return Arrays.stream(csv.split(","))
        .map(String::trim)
        .anyMatch(String.valueOf(value)::equals);
  }
}
