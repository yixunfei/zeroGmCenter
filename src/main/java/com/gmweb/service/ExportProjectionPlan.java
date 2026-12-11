package com.gmweb.service;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;

/**
 * Immutable, versioned rendering plan for one legacy export artifact.
 *
 * <p>The digest covers the version and the ordered rules through a canonical, length-delimited
 * UTF-8 encoding: every string is prefixed with its UTF-8 byte length (or {@code -1} for null), so
 * field content cannot forge a rule boundary. A plan cannot exist with a digest that does not
 * match its own rules.
 */
public record ExportProjectionPlan(int planVersion, List<ExportColumnRule> rules, String planSha256) {
  /** First plan algorithm: the previous per-row export masking semantics, captured once per column. */
  public static final int CURRENT_VERSION = 1;

  private static final String MAGIC = "LEGACY-EXPORT-PROJECTION-PLAN";

  public ExportProjectionPlan {
    if (planVersion < 1) throw new IllegalArgumentException("planVersion must be positive");
    rules = List.copyOf(Objects.requireNonNull(rules, "rules are required"));
    Objects.requireNonNull(planSha256, "planSha256 is required");
    String expected = sha256(canonicalBytes(planVersion, rules));
    if (!expected.equals(planSha256))
      throw new IllegalArgumentException("planSha256 does not match the canonical plan");
  }

  /** Builds a plan and its digest together; callers never supply a digest. */
  public static ExportProjectionPlan of(int planVersion, List<ExportColumnRule> rules) {
    List<ExportColumnRule> copy = List.copyOf(Objects.requireNonNull(rules, "rules are required"));
    return new ExportProjectionPlan(planVersion, copy, sha256(canonicalBytes(planVersion, copy)));
  }

  /**
   * Canonical bytes: magic line, {@code v=<version>}, {@code n=<count>}, then one rule per line as
   * four length-delimited fields separated by {@code |}. Strings are UTF-8 and {@code -1} marks
   * null, so the encoding is unambiguous for any field content.
   */
  static byte[] canonicalBytes(int planVersion, List<ExportColumnRule> rules) {
    StringBuilder out = new StringBuilder();
    out.append(MAGIC).append('\n');
    out.append("v=").append(planVersion).append('\n');
    out.append("n=").append(rules.size()).append('\n');
    for (ExportColumnRule rule : rules) {
      appendText(out, rule.field());
      out.append('|');
      appendText(out, rule.effect());
      out.append('|');
      appendText(out, rule.pattern());
      out.append('|');
      appendText(out, rule.policyState());
      out.append('\n');
    }
    return out.toString().getBytes(StandardCharsets.UTF_8);
  }

  private static void appendText(StringBuilder out, String value) {
    if (value == null) {
      out.append("-1:");
      return;
    }
    out.append(value.getBytes(StandardCharsets.UTF_8).length).append(':').append(value);
  }

  static String sha256(byte[] bytes) {
    try {
      return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException("SHA-256 is unavailable", e);
    }
  }
}
