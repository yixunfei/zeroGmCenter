package com.gmweb.service;

import java.util.Objects;
import java.util.Set;

/**
 * One column of a legacy export projection plan: the rule every row of a single artifact uses for
 * that column.
 *
 * <p>{@code effect} is {@link #CLEAR} or {@link #MASKED}. {@code pattern} is the normalized mask
 * pattern when the effect is {@code MASKED} and {@code null} when it is {@code CLEAR}. {@code
 * policyState} records what the capture saw at plan time and is diagnostic only: a disabled policy
 * constrains nothing, and an absent policy is not a revocation.
 */
public record ExportColumnRule(String field, String effect, String pattern, String policyState) {
  public static final String CLEAR = "CLEAR";
  public static final String MASKED = "MASKED";
  public static final String PRESENT = "PRESENT";
  public static final String ABSENT = "ABSENT";
  public static final String DISABLED = "DISABLED";

  private static final Set<String> EFFECTS = Set.of(CLEAR, MASKED);
  private static final Set<String> POLICY_STATES = Set.of(PRESENT, ABSENT, DISABLED);

  public ExportColumnRule {
    Objects.requireNonNull(field, "field is required");
    if (!EFFECTS.contains(effect))
      throw new IllegalArgumentException("Unsupported export effect: " + effect);
    if (!POLICY_STATES.contains(policyState))
      throw new IllegalArgumentException("Unsupported policy state: " + policyState);
    if (MASKED.equals(effect)) {
      if (!PRESENT.equals(policyState))
        throw new IllegalArgumentException("A masked rule requires a present policy");
      Objects.requireNonNull(pattern, "A masked rule requires a pattern");
    } else if (pattern != null) {
      throw new IllegalArgumentException("A clear rule carries no pattern");
    }
  }
}
