package com.gmweb.routing;

import com.gmweb.datasource.DataContract.Filter;
import com.gmweb.datasource.DataContract.Sort;
import com.gmweb.routing.MultiTargetContract.ReadMode;
import com.gmweb.routing.MultiTargetPlan.Plan;
import com.gmweb.routing.MultiTargetPlan.TargetPlan;
import com.gmweb.routing.RoutingContract.FieldMapping;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;

/**
 * The three per-target field sets of one describe (design §1.2, TYPE-01).
 *
 * <p>{@code compileFields} is every physical column the compiler must see: the actual SELECT columns plus every
 * predicate column, including an enforced or user filter that is not projected. {@code expectedResultFields} is only
 * the columns that actually appear in the SELECT output, in SELECT order. {@code logicalOutput} is the requested
 * projection plus the fixed {@code __gm_target} column and never a physical name.</p>
 *
 * <p>The ORDERED slice (H05-MULTI-TARGET-READ-ORDERED R1) adds the physical sort key and the physical stable key of
 * each target: the stable key is an explicitly registered logical field of the request, mapped through this target's
 * own frozen binding. It joins the result-verification set even when it is not projected (it must really be returned
 * to be compared), stays out of {@code logicalOutput}, and is never replaced by a guessed primary key.</p>
 *
 * <p>The DEDUP slice (H05-MULTI-TARGET-READ-DEDUP R1) adds the physical explicit dedup keys of an ORDERED +
 * EXPLICIT_KEY plan (design §3.3): each registered logical key maps through the same frozen binding, joins
 * {@code compileFields} and {@code expectedResultFields} exactly like the stable key, and never enters
 * {@code logicalOutput}.</p>
 */
final class MultiTargetFieldSets {
  static final String TARGET_COLUMN = "__gm_target";

  private MultiTargetFieldSets() {}

  /**
   * One target's three sets plus the physical key columns this slice orders or deduplicates by, all in request
   * order and with physical names kept off the logical output. Built through {@link #of} so a caller never has to
   * know the component order of this record.
   */
  record TargetFieldSets(int ordinal, List<String> compileFields, List<String> expectedResultFields,
      List<String> logicalOutput, List<String> sortPhysical, List<String> stableKeyPhysical,
      List<String> dedupPhysical) {
    static TargetFieldSets of(int ordinal, List<String> compileFields, List<String> expectedResultFields,
        List<String> logicalOutput, List<String> sortPhysical, List<String> stableKeyPhysical) {
      return new TargetFieldSets(ordinal, compileFields, expectedResultFields, logicalOutput, sortPhysical,
          stableKeyPhysical, List.of());
    }

    static TargetFieldSets of(int ordinal, List<String> compileFields, List<String> expectedResultFields,
        List<String> logicalOutput, List<String> sortPhysical, List<String> stableKeyPhysical,
        List<String> dedupPhysical) {
      return new TargetFieldSets(ordinal, compileFields, expectedResultFields, logicalOutput, sortPhysical,
          stableKeyPhysical, dedupPhysical);
    }
  }

  /** Builds the three sets of one accepted plan; the stable key is empty for an unordered plan. */
  static List<TargetFieldSets> build(Plan plan) {
    List<String> logicalOutput = logicalOutput(plan.query().fields());
    List<String> stableKey = stableKey(plan);
    List<String> dedupKeys = dedupKeys(plan);
    List<TargetFieldSets> sets = new ArrayList<>();
    for (TargetPlan target : plan.targets())
      sets.add(targetSets(plan.planId(), plan.targetCount(), target, plan.query().fields(),
          plan.query().filters(), plan.query().sort(), logicalOutput, stableKey, dedupKeys));
    return List.copyOf(sets);
  }

  /**
   * The frozen stable key of an ORDERED plan, validated here as the last guard before any physical mapping: 1..3
   * distinct non-blank logical fields. An unordered plan carries none. A shape this slice cannot read is a stable
   * contract rejection, never a silently unordered plan.
   */
  private static List<String> stableKey(Plan plan) {
    List<String> stableKey = plan.query().stableKey();
    if (stableKey == null) stableKey = List.of();
    if (stableKey.isEmpty()) return List.of();
    if (stableKey.size() < MultiTargetContract.MIN_STABLE_KEY || stableKey.size() > MultiTargetContract.MAX_STABLE_KEY
        || new LinkedHashSet<>(stableKey).size() != stableKey.size())
      throw mismatch(plan.planId(), plan.targetCount(), MultiTargetRejection.NO_TARGET_ORDINAL);
    for (String field : stableKey) if (field == null || field.isBlank())
      throw mismatch(plan.planId(), plan.targetCount(), MultiTargetRejection.NO_TARGET_ORDINAL);
    return List.copyOf(stableKey);
  }

  /**
   * The frozen explicit dedup keys of an ORDERED + EXPLICIT_KEY plan, validated here as the last guard before any
   * physical mapping: 1..3 distinct non-blank logical fields. Any other plan shape carries none (design §3.3).
   */
  private static List<String> dedupKeys(Plan plan) {
    List<String> keys = plan.query().dedupKeys();
    if (keys == null || keys.isEmpty()) return List.of();
    if (plan.dedup() != MultiTargetContract.DedupMode.EXPLICIT_KEY || plan.mode() != ReadMode.ORDERED
        || keys.size() < MultiTargetContract.MIN_DEDUP_KEYS || keys.size() > MultiTargetContract.MAX_DEDUP_KEYS
        || new LinkedHashSet<>(keys).size() != keys.size())
      throw mismatch(plan.planId(), plan.targetCount(), MultiTargetRejection.NO_TARGET_ORDINAL);
    for (String key : keys) if (key == null || key.isBlank())
      throw mismatch(plan.planId(), plan.targetCount(), MultiTargetRejection.NO_TARGET_ORDINAL);
    return List.copyOf(keys);
  }

  private static TargetFieldSets targetSets(String planId, int targetCount, TargetPlan target,
      List<String> projection, List<Filter> userFilters, List<Sort> sort, List<String> logicalOutput,
      List<String> stableKey, List<String> dedupKeys) {
    Map<String, String> physicalByLogical = mapping(planId, targetCount, target);
    int ordinal = target.ordinal();
    LinkedHashSet<String> result = new LinkedHashSet<>();
    for (String logical : projection) result.add(require(physicalByLogical, logical, planId, targetCount, ordinal));
    LinkedHashSet<String> sortPhysical = new LinkedHashSet<>();
    for (Sort item : sort) {
      String physical = require(physicalByLogical, item.field(), planId, targetCount, ordinal);
      sortPhysical.add(physical);
      result.add(physical);
    }
    LinkedHashSet<String> stablePhysical = new LinkedHashSet<>();
    for (String logical : stableKey) {
      // A repeated logical field is already refused; two distinct logical fields on one physical column stay legal
      // and share one result column (design §1.2/M41 shape), so the physical set is compared after de-duplication.
      String physical = require(physicalByLogical, logical, planId, targetCount, ordinal);
      stablePhysical.add(physical);
      result.add(physical);
    }
    // A dedup key must really be returned to be compared (design §3.3): it joins the result set even when it is
    // not projected and stays out of the logical output. The physical list keeps one entry per request key, in key
    // order, so two logical keys sharing one physical column still encode as two key fields.
    List<String> dedupPhysical = new ArrayList<>(dedupKeys.size());
    for (String logical : dedupKeys) {
      String physical = require(physicalByLogical, logical, planId, targetCount, ordinal);
      dedupPhysical.add(physical);
      result.add(physical);
    }
    LinkedHashSet<String> compile = new LinkedHashSet<>(result);
    for (Filter filter : userFilters)
      compile.add(require(physicalByLogical, filter.field(), planId, targetCount, ordinal));
    for (Filter filter : target.enforcedFilters())
      compile.add(enforcedColumn(filter.field(), planId, targetCount, ordinal));
    return new TargetFieldSets(ordinal, List.copyOf(compile), List.copyOf(result), logicalOutput,
        List.copyOf(sortPhysical), List.copyOf(stablePhysical), List.copyOf(dedupPhysical));
  }

  /** The requested projection plus the fixed target ordinal column; only these become caller-visible output. */
  static List<String> logicalOutput(List<String> projection) {
    List<String> output = new ArrayList<>(projection);
    output.add(TARGET_COLUMN);
    return List.copyOf(output);
  }

  /** The ORDERED request modes this slice reads; a plan-only or dedup-bearing shape is refused by its caller. */
  static boolean ordered(Plan plan) {
    return plan.mode() == ReadMode.ORDERED;
  }

  /**
   * Logical name to the single registered physical column. A repeated logical name is ambiguous and rejects; two
   * logical names on one physical column stay legal (design §1.2/§1.3, M41) and share one evidence row.
   */
  private static Map<String, String> mapping(String planId, int targetCount, TargetPlan target) {
    Map<String, String> byLogical = new LinkedHashMap<>();
    for (FieldMapping mapping : target.binding().mapping()) {
      if (mapping == null || mapping.logical() == null || mapping.logical().isBlank()
          || mapping.physical() == null || mapping.physical().isBlank()
          || byLogical.put(mapping.logical(), mapping.physical()) != null)
        throw mismatch(planId, targetCount, target.ordinal());
    }
    return byLogical;
  }

  private static String require(Map<String, String> mapping, String logical, String planId, int targetCount, int ordinal) {
    String physical = mapping.get(logical);
    if (physical == null) throw mismatch(planId, targetCount, ordinal);
    return physical;
  }

  /**
   * An enforced predicate is already physical: the planner freezes {@code resolution.enforcedFilters()} unchanged.
   * It is not required to be a logical VIEW column. A blank name cannot be proved, so it rejects.
   */
  private static String enforcedColumn(String physical, String planId, int targetCount, int ordinal) {
    if (physical == null || physical.isBlank()) throw mismatch(planId, targetCount, ordinal);
    return physical;
  }

  private static MultiTargetRejection mismatch(String planId, int targetCount, int ordinal) {
    return MultiTargetRejection.of(MultiTargetRejection.Code.CONTRACT_MISMATCH, planId, targetCount, ordinal);
  }
}
