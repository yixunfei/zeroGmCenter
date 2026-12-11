package com.gmweb.routing.cache;

import com.gmweb.routing.DatasetFieldAccess;
import com.gmweb.routing.RoutingContract.DatasetView;
import com.gmweb.routing.RoutingContract.PreviewRequest;
import com.gmweb.service.FieldPolicyService;
import com.gmweb.service.FieldPolicyService.Action;
import com.gmweb.service.FieldPolicyService.Decision;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Collections;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;

/**
 * Immutable evidence sampled once per involved field and action, not an authorization gate or
 * an atomic database snapshot. Callers own request validation, subject/context consistency and
 * subsequent prepare/comparison/consumption. Capture may query policy storage and must run outside
 * any future coordinator lock. No request, filter value or dependency is retained.
 */
public final class PreviewCachePolicySnapshot {
  /** Complete immutable decisions; explicit access is allowed, implicit printing is redacted. */
  public record FieldDecisionPair(Decision view, Decision search) {
    public FieldDecisionPair {
      Objects.requireNonNull(view, "VIEW decision is required");
      Objects.requireNonNull(search, "SEARCH decision is required");
    }

    @Override
    public String toString() { return "FieldDecisionPair[redacted]"; }
  }

  private final Map<String, FieldDecisionPair> byField;
  private final String fingerprint;

  private PreviewCachePolicySnapshot(Map<String, FieldDecisionPair> captured) {
    byField = Collections.unmodifiableMap(new LinkedHashMap<>(captured));
    fingerprint = fingerprintOf(byField);
  }

  /**
   * Samples VIEW then SEARCH exactly once for each distinct field, in projection/filter/sort order.
   * Intended for validated non-aggregation requests. Missing structural inputs fail explicitly;
   * policy failures propagate unchanged, without retries or publishing a partial snapshot.
   */
  public static PreviewCachePolicySnapshot capture(DatasetView dataset, PreviewRequest request,
      DatasetFieldAccess access, FieldPolicyService policies) {
    return capture(dataset, request, access, policies, false);
  }

  static PreviewCachePolicySnapshot captureDirect(DatasetView dataset, PreviewRequest request,
      DatasetFieldAccess access, FieldPolicyService policies) {
    return capture(dataset, request, access, policies, true);
  }

  private static PreviewCachePolicySnapshot capture(DatasetView dataset, PreviewRequest request,
      DatasetFieldAccess access, FieldPolicyService policies, boolean direct) {
    Objects.requireNonNull(dataset, "dataset is required");
    Objects.requireNonNull(request, "request is required");
    Objects.requireNonNull(access, "field access is required");
    Objects.requireNonNull(policies, "policy service is required");
    Objects.requireNonNull(request.context(), "request context is required");
    if (request.aggregation() != null) {
      throw new IllegalArgumentException("Aggregation policy snapshots are not supported");
    }
    Set<String> fields = involvedFields(request);
    String resource = Objects.requireNonNull(access.resource(dataset.id()), "resource is required");
    Map<String, FieldDecisionPair> captured = new LinkedHashMap<>();
    if (direct) {
      var decisionsByField = policies.decideViewAndSearch(resource, fields);
      for (String field : fields) {
        var decisions = decisionsByField.get(field);
        captured.put(field, new FieldDecisionPair(decisions.view(), decisions.search()));
      }
    } else {
      for (String field : fields) {
        Decision view = Objects.requireNonNull(policies.decide(resource, field, Action.VIEW),
            "VIEW decision is required");
        Decision search = Objects.requireNonNull(policies.decide(resource, field, Action.SEARCH),
            "SEARCH decision is required");
        captured.put(field, new FieldDecisionPair(view, search));
      }
    }
    return new PreviewCachePolicySnapshot(captured);
  }

  private static Set<String> involvedFields(PreviewRequest request) {
    Set<String> fields = new LinkedHashSet<>();
    for (String field : Objects.requireNonNull(request.fields(), "fields are required")) {
      fields.add(Objects.requireNonNull(field, "field name is required"));
    }
    for (var filter : Objects.requireNonNull(request.allFilters(), "filters are required")) {
      Objects.requireNonNull(filter, "filter is required");
      fields.add(Objects.requireNonNull(filter.field(), "filter field is required"));
    }
    if (request.filterGroup() != null) fields.addAll(request.filterGroup().scopeFields());
    for (var sort : Objects.requireNonNull(request.sort(), "sort is required")) {
      Objects.requireNonNull(sort, "sort item is required");
      fields.add(Objects.requireNonNull(sort.field(), "sort field is required"));
    }
    return fields;
  }

  public Map<String, FieldDecisionPair> byField() { return byField; }

  /** Summary/key material only; never an authorization decision or a substitute for sameAs. */
  public String fingerprint() { return fingerprint; }

  /** Map and record content equality compares both complete decisions, ignoring capture order. */
  public boolean sameAs(PreviewCachePolicySnapshot other) {
    return other != null && byField.equals(other.byField);
  }

  @Override
  public String toString() { return "PreviewCachePolicySnapshot[redacted]"; }

  /**
   * SHA-256 over format byte 1, big-endian int32 field count, then fields in String natural order.
   * Each entry is string(name), VIEW tag 0x10 + decision, SEARCH tag 0x11 + decision.
   * Decision order: allowed, masked, maskPattern, reason. Booleans: tag 0x02 + byte 0/1.
   * Strings: null tag 0x00; otherwise tag 0x01 + big-endian int32 UTF-8 byte count + bytes.
   * Encoding is streamed into the digest; no canonical byte array is retained.
   */
  private static String fingerprintOf(Map<String, FieldDecisionPair> captured) {
    MessageDigest digest;
    try {
      digest = MessageDigest.getInstance("SHA-256");
    } catch (NoSuchAlgorithmException impossible) {
      throw new IllegalStateException("SHA-256 is unavailable", impossible);
    }
    digest.update((byte) 1);
    putInt(digest, captured.size());
    for (var entry : new TreeMap<>(captured).entrySet()) {
      putString(digest, entry.getKey());
      digest.update((byte) 0x10);
      putDecision(digest, entry.getValue().view());
      digest.update((byte) 0x11);
      putDecision(digest, entry.getValue().search());
    }
    return HexFormat.of().formatHex(digest.digest());
  }

  private static void putDecision(MessageDigest digest, Decision decision) {
    putBoolean(digest, decision.allowed());
    putBoolean(digest, decision.masked());
    putString(digest, decision.maskPattern());
    putString(digest, decision.reason());
  }

  private static void putBoolean(MessageDigest digest, boolean value) {
    digest.update((byte) 2);
    digest.update((byte) (value ? 1 : 0));
  }

  private static void putString(MessageDigest digest, String value) {
    if (value == null) {
      digest.update((byte) 0);
      return;
    }
    byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
    digest.update((byte) 1);
    putInt(digest, bytes.length);
    digest.update(bytes);
  }

  private static void putInt(MessageDigest digest, int value) {
    digest.update(ByteBuffer.allocate(Integer.BYTES).putInt(value).array());
  }
}
