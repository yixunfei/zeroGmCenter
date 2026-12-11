package com.gmweb.routing;

import com.gmweb.datasource.DataContract.ValueType;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Cross-target admission of one logical result column (design §1.2 type table).
 *
 * <p>Evidence is what {@code fields()} returned at describe time. This does not claim that a future row-query
 * {@code ResultSetMetaData} was verified. Predicate-only columns are not compared here.</p>
 */
final class MultiTargetTypeAdmission {
  private static final Pattern DECIMAL = Pattern.compile("DECIMAL\\((\\d+),(\\d+)\\)");

  private MultiTargetTypeAdmission() {}

  /** The physical evidence of one logical column on one target, reduced to what the type table compares. */
  record Evidence(ValueType valueType, String nativeType) {}

  /**
   * Per-target gate applied to every result column before any cross-target comparison (design §1.2): a
   * {@code DECIMAL} result must carry its strict {@code DECIMAL(p,s)} descriptor, and a null native type is only
   * the legacy categories the type table names. Evidence the column itself cannot prove rejects here already, so
   * the gate does not depend on the target count.
   */
  static boolean describable(Evidence evidence) {
    if (evidence == null || evidence.valueType() == null) return false;
    if (evidence.valueType() == ValueType.DECIMAL)
      return evidence.nativeType() != null && DECIMAL.matcher(evidence.nativeType()).matches();
    return evidence.nativeType() == null ? nullablePair(evidence.valueType()) : !evidence.nativeType().isBlank();
  }

  /** True when the two describe-time evidences may share one logical output column. */
  static boolean compatible(Evidence left, Evidence right) {
    if (left == null || right == null || left.valueType() == null || right.valueType() == null) return false;
    if (left.valueType() != right.valueType()) return false;
    String leftNative = left.nativeType();
    String rightNative = right.nativeType();
    if (leftNative == null && rightNative == null) return nullablePair(left.valueType());
    if (leftNative == null || rightNative == null) return false;
    if ("BIGINT UNSIGNED".equals(leftNative) && "BIGINT UNSIGNED".equals(rightNative))
      return left.valueType() == ValueType.INTEGER;
    return sameDecimal(leftNative, rightNative);
  }

  /**
   * A dedup key column must be one of the scalar, exactly comparable categories of the type table (design §3.3.1):
   * {@code ARRAY}, {@code OBJECT} and {@code UNKNOWN} can never prove an exact key equality and are rejected at
   * describe time, before any row query.
   */
  static boolean scalarKey(ValueType type) {
    return type == ValueType.STRING || type == ValueType.INTEGER || type == ValueType.DECIMAL
        || type == ValueType.BOOLEAN || type == ValueType.DATE || type == ValueType.DATETIME;
  }

  /** Null native type is the legacy channel, and only for the categories the type table names. */
  private static boolean nullablePair(ValueType type) {
    return type == ValueType.INTEGER || type == ValueType.STRING || type == ValueType.BOOLEAN
        || type == ValueType.DATE || type == ValueType.DATETIME;
  }

  /** DECIMAL is admitted only when precision and scale are both identical. A missing descriptor is not DECIMAL. */
  private static boolean sameDecimal(String left, String right) {
    Matcher leftMatch = DECIMAL.matcher(left);
    Matcher rightMatch = DECIMAL.matcher(right);
    if (!leftMatch.matches() || !rightMatch.matches()) return false;
    return leftMatch.group(1).equals(rightMatch.group(1)) && leftMatch.group(2).equals(rightMatch.group(2));
  }
}
