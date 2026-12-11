package com.gmweb.routing;

import com.gmweb.datasource.DataContract.Filter;
import com.gmweb.datasource.DataContract.Operator;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * Shared in-memory value normalisation of the multi-target plan slice (H05 R2): the freezing of legal filter values
 * for plan snapshots and the canonical identity tokens of the duplicate-source check. Legal values are {@code null},
 * immutable JDK scalars (String, Boolean, Integer/Long/Short/Byte, BigInteger, BigDecimal, Float, Double) and lists of
 * such scalars (IN candidates). Any other shape cannot be frozen reliably and is rejected with a fixed message that
 * never echoes the rejected value.
 *
 * <p>Identity tokens are self-delimiting: type tag, payload length, ':' and payload. Two conditions produce the same
 * token exactly when field, operator and canonical value are equal, so no separator inside a field name or value
 * (for example the text {@code "|"} or {@code ", "}) and no list/text boundary can make two different enforced
 * conditions collide, while candidate order inside an IN list stays order-insensitive. Tokens live in memory only and
 * never reach audit records, logs or responses.</p>
 */
final class MultiTargetFilterValues {
  private MultiTargetFilterValues() {}

  /** Fixed rejection message; deliberately carries no rejected value detail. */
  static final String UNSUPPORTED_VALUE_SHAPE = "多目标筛选值必须为标量或标量候选列表";

  /** Deeply frozen copy: the outer list, every filter value and every IN element is immutable. */
  static List<Filter> frozen(List<Filter> filters) {
    List<Filter> copy = new ArrayList<>(filters.size());
    for (Filter filter : filters) copy.add(frozen(filter));
    return List.copyOf(copy);
  }

  /** One filter whose value is a frozen copy; scalars are already immutable and are kept as-is. */
  static Filter frozen(Filter filter) {
    return filter.withValue(frozenValue(filter.value()));
  }

  static Object frozenValue(Object value) {
    if (value == null || isScalar(value)) return value;
    if (value instanceof List<?> values) {
      List<Object> frozen = new ArrayList<>(values.size());
      for (Object element : values) {
        if (!isScalar(element)) throw new IllegalArgumentException(UNSUPPORTED_VALUE_SHAPE);
        frozen.add(element);
      }
      return List.copyOf(frozen);
    }
    throw new IllegalArgumentException(UNSUPPORTED_VALUE_SHAPE);
  }

  private static boolean isScalar(Object value) {
    return value instanceof String || value instanceof Boolean
        || value instanceof Integer || value instanceof Long || value instanceof Short || value instanceof Byte
        || value instanceof BigInteger || value instanceof BigDecimal
        || value instanceof Float || value instanceof Double;
  }

  /** Canonical identity token of one enforced condition: field, operator and value are framed separately. */
  static String canonical(Filter filter) {
    return token('F', text(filter.field()) + operator(filter.operator()) + value(filter.value()));
  }

  private static String operator(Operator operator) {
    return operator == null ? token('N', "") : token('O', operator.name());
  }

  /** Null-safe text token: null encodes as an explicit N token instead of colliding with the text "null". */
  static String text(String value) {
    return value == null ? token('N', "") : token('S', value);
  }

  /** Self-delimiting token: type tag + payload length + ':' + payload; equal tokens mean equal structured values. */
  static String token(char tag, String payload) {
    return new StringBuilder(4 + payload.length()).append(tag).append(payload.length()).append(':').append(payload)
        .toString();
  }

  private static String value(Object value) {
    if (value == null) return token('N', "");
    if (value instanceof String text) return token('S', text);
    if (value instanceof Boolean flag) return token('B', flag.booleanValue() ? "1" : "0");
    if (value instanceof Integer || value instanceof Long || value instanceof Short || value instanceof Byte
        || value instanceof BigInteger) return token('I', value.toString());
    if (value instanceof BigDecimal decimal)
      return token('D', decimal.unscaledValue().toString() + "/" + decimal.scale());
    if (value instanceof Float || value instanceof Double)
      return token('R', String.format("%016x", Double.doubleToLongBits(((Number) value).doubleValue())));
    if (value instanceof List<?> values) {
      List<String> elements = new ArrayList<>(values.size());
      for (Object element : values) {
        if (!isScalar(element)) throw new IllegalArgumentException(UNSUPPORTED_VALUE_SHAPE);
        elements.add(value(element));
      }
      Collections.sort(elements);
      return token('L', String.join("", elements));
    }
    throw new IllegalArgumentException(UNSUPPORTED_VALUE_SHAPE);
  }
}
