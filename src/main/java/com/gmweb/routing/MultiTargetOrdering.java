package com.gmweb.routing;

import com.gmweb.datasource.DataContract.ValueType;
import com.gmweb.routing.MultiTargetDescribeResult.ColumnEvidence;
import com.gmweb.routing.MultiTargetDescribeResult.TargetEvidence;
import com.gmweb.routing.MultiTargetPlan.Plan;
import com.gmweb.routing.MultiTargetPlan.TargetPlan;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Map;

/**
 * The single global order tuple of an ORDERED read (H05-MULTI-TARGET-READ-ORDERED R1, design §3.2 ORDER-01/ORDER-02).
 *
 * <pre>
 * T = (s1, s2, ..., sm, k1, k2, ..., kn, routeId, bindingId, ordinal)
 * </pre>
 *
 * <p>One comparator, one value-normalization rule, used by the SQL push-down, the per-target cursor order and the
 * k-way merge alike - there is no per-connector sort copy and no physical row text comparison. Each component is
 * compared as: a null on either side decides that component immediately, and nulls always sort last whether the
 * requested direction is ascending or descending; otherwise the requested direction is applied to the normalized
 * comparison of the two real values. Values are compared natively - integers and decimals numerically (never through
 * {@code double}), a {@code DECIMAL(p,s)} column read through the accepted plain-text channel as decimal text,
 * strings by UTF-8 bytes, booleans {@code false<true}, dates and instants on their time line. The final three
 * components are per-target constants that separate otherwise equal tuples across sources, with {@code ordinal} last
 * so it can never fake a source-internal order.</p>
 *
 * <p>Each logical sort/stable-key component maps to its own physical column per target, and the describe-time type
 * admission already proved those columns comparable; a component whose targets disagree on {@code ValueType}, or a
 * pair this class cannot prove comparable, is a stable contract rejection instead of a guess or a fallback order.</p>
 */
final class MultiTargetOrdering {
  private final List<Component> components;
  private final Plan plan;

  private MultiTargetOrdering(List<Component> components, Plan plan) {
    this.components = components;
    this.plan = plan;
  }


  /** One tuple component: the physical column per target ordinal plus the comparison facts it needs. */
  private record Component(List<String> physical, ValueType valueType, boolean descending) {}

  /** The current row of one target: its ordinal and the raw physical values the cursor returned (never null). */
  record Row(int ordinal, Map<String, Object> values) {}

  /**
   * Builds the tuple of one plan from the frozen facts only: the physical sort columns in request order, then the
   * physical stable key columns in registration order, then the three target constants. Every column must already be
   * part of the frozen describe evidence of its target; a missing or type-inconsistent component is a contract
   * rejection, never a silently skipped one.
   */
  static MultiTargetOrdering of(Plan plan, List<MultiTargetFieldSets.TargetFieldSets> sets,
      List<TargetEvidence> evidence) {
    List<Component> components = new ArrayList<>();
    for (int index = 0; index < sortCount(sets); index++)
      components.add(component(plan, sets, evidence, index, true, sortDescending(plan, index)));
    for (int index = 0; index < stableKeyCount(sets); index++)
      components.add(component(plan, sets, evidence, index, false, false));
    return new MultiTargetOrdering(List.copyOf(components), plan);
  }

  /** The requested sort direction of one tuple position; the stable key is always ascending. */
  private static boolean sortDescending(Plan plan, int index) {
    List<com.gmweb.datasource.DataContract.Sort> sort = plan.query().sort();
    return index < sort.size() && sort.get(index).descending();
  }

  private static int sortCount(List<MultiTargetFieldSets.TargetFieldSets> sets) {
    return sets.isEmpty() ? 0 : sets.get(0).sortPhysical().size();
  }

  private static int stableKeyCount(List<MultiTargetFieldSets.TargetFieldSets> sets) {
    return sets.isEmpty() ? 0 : sets.get(0).stableKeyPhysical().size();
  }

  /**
   * One component across every target: the physical name of this tuple position per ordinal (the sort direction
   * belongs to the request, the stable key is always ascending). Two targets proving the same logical column as
   * different {@code ValueType}s cannot be compared and reject here, mirroring the describe-time admission table.
   */
  private static Component component(Plan plan, List<MultiTargetFieldSets.TargetFieldSets> sets,
      List<TargetEvidence> evidence, int index, boolean sorting, boolean descending) {    List<String> physical = new ArrayList<>();
    ValueType type = null;
    for (TargetPlan target : plan.targets()) {
      MultiTargetFieldSets.TargetFieldSets set = sets.get(target.ordinal());
      List<String> names = sorting ? set.sortPhysical() : set.stableKeyPhysical();
      if (index >= names.size()) throw mismatch(plan, target.ordinal());
      String name = names.get(index);
      ColumnEvidence column = column(evidence.get(target.ordinal()), name);
      if (column == null || column.valueType() == null) throw mismatch(plan, target.ordinal());
      if (type == null) type = column.valueType();
      else if (type != column.valueType()) throw mismatch(plan, target.ordinal());
      physical.add(name);
    }
    return new Component(List.copyOf(physical), type, sorting && descending);
  }

  private static ColumnEvidence column(TargetEvidence evidence, String physical) {
    for (ColumnEvidence column : evidence.columns())
      if (column.resultReturned() && physical.equals(column.physicalName())) return column;
    return null;
  }

  /** Orders two window heads by the full tuple. */
  int compare(Row left, Row right) {
    for (int index = 0; index < components.size(); index++) {
      Component component = components.get(index);
      int verdict = compareValue(component, value(left, component), value(right, component));
      if (verdict != 0) return verdict;
    }
    return compareConstants(left, right);
  }

  /** The per-target constants of the tuple: route, binding, then the request ordinal (design §3.2). */
  private int compareConstants(Row left, Row right) {
    TargetPlan leftTarget = plan.targets().get(left.ordinal());
    TargetPlan rightTarget = plan.targets().get(right.ordinal());
    int route = Long.compare(leftTarget.routeId(), rightTarget.routeId());
    if (route != 0) return route;
    int binding = Long.compare(leftTarget.bindingId(), rightTarget.bindingId());
    if (binding != 0) return binding;
    return Integer.compare(left.ordinal(), right.ordinal());
  }

  private static Object value(Row row, Component component) {
    String name = component.physical().get(row.ordinal());
    return row.values().get(name);
  }

  /**
   * One component: null-last first, then the requested direction over the normalized comparison. The null rule is
   * independent of the direction because both directions place nulls last (design §3.2/M15).
   */
  static int compareValue(Component component, Object left, Object right) {
    if (left == null || right == null) {
      if (left == null && right == null) return 0;
      return left == null ? 1 : -1;
    }
    int verdict = compareNonNull(component, left, right);
    return component.descending() ? -verdict : verdict;
  }

  /** The native, direction-free comparison of two non-null values of one admitted component. */
  private static int compareNonNull(Component component, Object left, Object right) {
    if (isNumber(left) && isNumber(right)) return number(left).compareTo(number(right));
    if (component.valueType() == ValueType.DECIMAL && isDecimalText(left) && isDecimalText(right))
      return decimalText(left).compareTo(decimalText(right));
    if (left instanceof byte[] bytes && right instanceof byte[] other) return Arrays.compareUnsigned(bytes, other);
    if (left instanceof Boolean leftBoolean && right instanceof Boolean rightBoolean)
      return Boolean.compare(leftBoolean, rightBoolean);
    if (component.valueType() == ValueType.STRING || component.valueType() == ValueType.UNKNOWN
        || component.valueType() == ValueType.OBJECT || component.valueType() == ValueType.ARRAY)
      return compareText(left, right);
    if (left instanceof Comparable && left.getClass() == right.getClass()) return compareComparable(left, right);
    return compareText(left, right);
  }

  /**
   * A {@code DECIMAL(p,s)} column reaches this layer as the accepted plain-text scale channel (H04
   * {@code toPlainString}); comparing that text numerically keeps the scale honest and never turns a big value into a
   * {@code double}. A non-numeric value on such a component is an unproved comparison and is refused by the caller.
   */
  private static boolean isDecimalText(Object value) {
    if (!(value instanceof String text)) return false;
    try {
      new BigDecimal(text.trim());
      return true;
    } catch (NumberFormatException invalid) {
      return false;
    }
  }

  private static BigDecimal decimalText(Object value) {
    return new BigDecimal(((String) value).trim());
  }

  private static boolean isNumber(Object value) {
    return value instanceof BigDecimal || value instanceof BigInteger || value instanceof Byte
        || value instanceof Short || value instanceof Integer || value instanceof Long || value instanceof Float
        || value instanceof Double;
  }

  /** Exact numeric comparison without a {@code double} round trip for any integral or decimal value. */
  private static BigDecimal number(Object value) {
    if (value instanceof BigDecimal decimal) return decimal;
    if (value instanceof BigInteger integer) return new BigDecimal(integer);
    if (value instanceof Float || value instanceof Double) return new BigDecimal(value.toString());
    return BigDecimal.valueOf(((Number) value).longValue());
  }

  @SuppressWarnings({"unchecked", "rawtypes"})
  private static int compareComparable(Object left, Object right) {
    return ((Comparable) left).compareTo(right);
  }

  /** The last resort of an unusual but same-typed channel: exact UTF-8 byte order, never a locale-dependent one. */
  private static int compareText(Object left, Object right) {
    return Arrays.compareUnsigned(left.toString().getBytes(StandardCharsets.UTF_8),
        right.toString().getBytes(StandardCharsets.UTF_8));
  }

  private static MultiTargetRejection mismatch(Plan plan, int ordinal) {
    return MultiTargetRejection.of(MultiTargetRejection.Code.CONTRACT_MISMATCH, plan.planId(), plan.targetCount(),
        ordinal);
  }

  /** Comparator view over the window heads; the merge uses it for its bounded minimum selection. */
  Comparator<Row> asComparator() { return this::compare; }

  int componentCount() { return components.size(); }
}
