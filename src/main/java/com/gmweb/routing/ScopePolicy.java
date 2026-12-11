package com.gmweb.routing;

import java.util.*;

/** Orthogonal selectors: absent dimensions and wildcard dimensions have different meanings. */
public record ScopePolicy(Map<Dimension, Selector> selectors) {
  public enum Dimension { ENVIRONMENT, REGION, CHANNEL, ZONE }
  public enum Mode { ANY, EXACT, UNSCOPED }
  public record Selector(Mode mode, String value) {
    public Selector {
      if (mode == null) throw new IllegalArgumentException("请选择范围匹配方式");
      if (mode == Mode.EXACT && (value == null || value.isBlank() || value.length() > 128))
        throw new IllegalArgumentException("精确范围必须指定有效值");
      if (mode != Mode.EXACT) value = null;
    }
    boolean matches(String actual) {
      return mode == Mode.ANY || (mode == Mode.UNSCOPED ? actual == null : value.equals(actual));
    }
    boolean subsetOf(Selector other) { return other.mode == Mode.ANY || equals(other); }
    boolean overlaps(Selector other) { return mode == Mode.ANY || other.mode == Mode.ANY || equals(other); }
  }
  public ScopePolicy {
    EnumMap<Dimension, Selector> normalized = new EnumMap<>(Dimension.class);
    for (Dimension dimension : Dimension.values()) {
      Selector selector = selectors == null ? null : selectors.get(dimension);
      normalized.put(dimension, selector == null ? new Selector(Mode.ANY, null) : selector);
    }
    selectors = Collections.unmodifiableMap(normalized);
  }
  public boolean matches(Map<Dimension, String> context) {
    return selectors.entrySet().stream().allMatch(entry -> entry.getValue().matches(context.get(entry.getKey())));
  }
  public boolean moreSpecificThan(ScopePolicy other) {
    return !equals(other) && selectors.entrySet().stream().allMatch(entry -> entry.getValue().subsetOf(other.selectors.get(entry.getKey())));
  }
  public boolean overlaps(ScopePolicy other) {
    return selectors.entrySet().stream().allMatch(entry -> entry.getValue().overlaps(other.selectors.get(entry.getKey())));
  }
}
