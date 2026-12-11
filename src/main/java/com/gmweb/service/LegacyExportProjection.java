package com.gmweb.service;

import com.gmweb.model.FieldPolicy;
import com.gmweb.repo.FieldPolicyRepository;
import com.gmweb.security.TenantContext;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import org.springframework.stereotype.Service;

/**
 * Captures one column-level rendering plan for a legacy export artifact and applies it to every
 * row.
 *
 * <p>{@link #plan} is a read, not a pure function: under the worker tenant it asks the policy
 * repository exactly once per final column and freezes the answers. {@link #apply} never reads a
 * policy repository, permission or thread context, so one artifact cannot mix two rules for the
 * same column. Callers capture once after the final columns are known and before the first row.
 */
@Service
public class LegacyExportProjection {
  static final Set<String> PATTERNS = Set.of("ACCOUNT", "EMAIL", "PHONE", "FULL", "GENERIC");

  private final FieldPolicyRepository policies;
  private final FieldPolicyService fieldPolicies;

  public LegacyExportProjection(FieldPolicyRepository policies, FieldPolicyService fieldPolicies) {
    this.policies = policies;
    this.fieldPolicies = fieldPolicies;
  }

  /** Captures the rule for each final column, in order, reading each column exactly once. */
  public ExportProjectionPlan plan(String resourceKind, List<String> columns) {
    Objects.requireNonNull(columns, "columns are required");
    long tenant = TenantContext.require();
    List<ExportColumnRule> rules = new ArrayList<>(columns.size());
    for (String column : columns) rules.add(rule(tenant, resourceKind, column));
    return ExportProjectionPlan.of(ExportProjectionPlan.CURRENT_VERSION, rules);
  }

  private ExportColumnRule rule(long tenant, String resourceKind, String column) {
    Optional<FieldPolicy> found =
        policies.findByTenantIdAndResourceKindAndFieldName(tenant, resourceKind, column);
    if (found.isEmpty())
      return new ExportColumnRule(column, ExportColumnRule.CLEAR, null, ExportColumnRule.ABSENT);
    FieldPolicy policy = found.get();
    if (!policy.isEnabled())
      return new ExportColumnRule(column, ExportColumnRule.CLEAR, null, ExportColumnRule.DISABLED);
    if (!policy.isMasked())
      return new ExportColumnRule(column, ExportColumnRule.CLEAR, null, ExportColumnRule.PRESENT);
    return new ExportColumnRule(
        column,
        ExportColumnRule.MASKED,
        normalizePattern(policy.getMaskPattern()),
        ExportColumnRule.PRESENT);
  }

  /**
   * Mirrors {@code FieldPolicyService.mask}: null and every unknown token fall back to GENERIC,
   * known tokens are case-insensitive, and no trimming happens before the lookup.
   */
  static String normalizePattern(String pattern) {
    if (pattern == null) return "GENERIC";
    String upper = pattern.toUpperCase(Locale.ROOT);
    return PATTERNS.contains(upper) ? upper : "GENERIC";
  }

  /** Renders one row from the frozen plan; the input row is never modified. */
  public Map<String, Object> apply(ExportProjectionPlan plan, Map<String, Object> row) {
    Objects.requireNonNull(plan, "plan is required");
    Objects.requireNonNull(row, "row is required");
    Map<String, Object> projected = new LinkedHashMap<>();
    for (ExportColumnRule rule : plan.rules()) {
      Object value = row.get(rule.field());
      if (ExportColumnRule.MASKED.equals(rule.effect()) && value != null)
        value = fieldPolicies.mask(String.valueOf(value), rule.pattern());
      projected.put(rule.field(), value);
    }
    return projected;
  }
}
