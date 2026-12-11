package com.gmweb.approvaltarget.config;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.OptionalLong;
import java.util.Set;
import java.util.function.Supplier;
import org.yaml.snakeyaml.nodes.Node;
import org.yaml.snakeyaml.nodes.NodeTuple;
import org.yaml.snakeyaml.nodes.ScalarNode;
import org.yaml.snakeyaml.nodes.Tag;
import static com.gmweb.approvaltarget.config.ApprovalConfigValues.*;
import static com.gmweb.approvaltarget.config.ApprovalConfigYaml.*;

/** Projects one complete YAML document, preserving ambiguity and budget failures. */
final class ApprovalConfigProjection {
  private ApprovalConfigProjection() {}
  private record Identity(long tenant, long user) {
    @Override public String toString() { return "ConfigIdentity"; }
  }
  private record Link(long tenant, NodeTuple pair, Identity identity, boolean certain) {
    @Override public String toString() { return "ConfigLink"; }
  }
  private record Body(Node node, boolean canonical) {
    @Override public String toString() { return "ConfigBody"; }
  }
  private record Targets(List<NodeTuple> pairs, boolean unambiguous) {
    @Override public String toString() { return "ConfigTargets"; }
  }

  static DecodedPublication project(Map<Long, ApprovalConfigDecoder.Manifest> manifest, String yaml) {
    var pairs = mapping(tenantNodes(yaml)).getValue();
    if (pairs.size() > MAX_TENANTS) throw new ConfigUnavailableException();
    Map<Long, List<Body>> bodies = new LinkedHashMap<>();
    for (NodeTuple pair : pairs) {
      if (!(pair.getKeyNode() instanceof ScalarNode key) || !Tag.STR.equals(key.getTag()))
        throw new ConfigUnavailableException();
      Id id = id(key);
      var slot = manifest.get(id.value());
      if (slot == null || !slot.present()) throw new ConfigUnavailableException();
      bodies.computeIfAbsent(id.value(), ignored -> new ArrayList<>()).add(new Body(pair.getValueNode(), id.canonical()));
    }
    for (var entry : manifest.entrySet()) {
      if (entry.getValue().present() != bodies.containsKey(entry.getKey())) throw new ConfigUnavailableException();
    }

    Map<Long, List<Targets>> targetsByTenant = new LinkedHashMap<>();
    Map<String, List<Link>> refs = new HashMap<>(), endpoints = new HashMap<>();
    boolean ambiguousIdentity = false;
    for (var entry : bodies.entrySet()) {
      long tenant = entry.getKey();
      var slot = manifest.get(tenant);
      List<Targets> groups = new ArrayList<>();
      int count = slot.tombstones().size();
      for (Body body : entry.getValue()) {
        Targets targets = targets(body.node());
        groups.add(targets);
        count += targets.pairs().size();
        if (count > MAX_TARGETS) throw new ConfigUnavailableException();
        if (!targets.unambiguous()) ambiguousIdentity = true;
        if (!targets.unambiguous() && !slot.tombstones().isEmpty()) throw new ConfigUnavailableException();
        for (NodeTuple pair : targets.pairs()) {
          String key;
          String ref;
          try {
            key = string(pair.getKeyNode(), 128);
            ref = string(oneField(pair.getValueNode(), "targetRef"), 128);
          } catch (RuntimeException ignored) {
            ambiguousIdentity = true;
            if (!slot.tombstones().isEmpty()) throw new ConfigUnavailableException();
            continue;
          }
          if (slot.tombstones().contains(key) || slot.tombstones().contains(ref))
            throw new ConfigUnavailableException();
          var user = attempt(() -> canonicalId(oneField(pair.getValueNode(), "userId")));
          var endpoint = attempt(() -> ApprovalConfigUri.parse(
              string(oneField(pair.getValueNode(), "endpoint"), 512)).endpoint());
          if (user.isEmpty() || endpoint.isEmpty()) ambiguousIdentity = true;
          Identity identity = user.map(value -> new Identity(tenant, value)).orElse(null);
          Link link = new Link(tenant, pair, identity, identity != null);
          index(refs, key, link); index(refs, ref, link);
          if (endpoint.isPresent()) index(endpoints, endpoint.get(), link);
          else {
            // Duplicate endpoint fields can conceal a collision even though none is selectable.
            for (String possible : possibleEndpoints(pair.getValueNode()))
              index(endpoints, possible, new Link(tenant, pair, identity, false));
          }
        }
      }
      targetsByTenant.put(tenant, groups);
    }
    // An unindexable identity in a different body could conceal a cross-tenant conflict.
    if (ambiguousIdentity && bodies.size() > 1) throw new ConfigUnavailableException();
    Set<Long> conflicts = new HashSet<>();
    Set<NodeTuple> excluded = Collections.newSetFromMap(new IdentityHashMap<>());
    conflicts(refs, conflicts, excluded);
    conflicts(endpoints, conflicts, excluded);

    Map<Long, DecodedTenant> result = new LinkedHashMap<>();
    for (var entry : manifest.entrySet()) {
      long tenant = entry.getKey();
      var slot = entry.getValue();
      TenantFact fact;
      if (!slot.present()) fact = new Absent();
      else {
        List<Body> body = bodies.get(tenant);
        Targets targets = targetsByTenant.get(tenant).get(0);
        boolean isolated = body.size() == 1 && body.get(0).canonical() && targets.unambiguous();
        if (conflicts.contains(tenant)) {
          fact = new Invalid(InvalidCode.CONFLICT, isolated
              ? partials(tenant, targets.pairs(), slot.tombstones(), excluded) : Map.of());
        } else {
          try {
            if (!isolated) throw invalid();
            fact = new Present(tenant(tenant, body.get(0).node(), slot.tombstones()));
          } catch (RuntimeException ignored) {
            Map<String, PartialCandidate> partials = isolated
                ? partials(tenant, targets.pairs(), slot.tombstones(), excluded) : Map.of();
            fact = new Invalid(InvalidCode.STRUCTURE_INVALID, partials);
          }
        }
      }
      result.put(tenant, new DecodedTenant(slot.scopeId(), RefDomain.ALL_LEGAL_ROUTE_REFS_V1, fact));
    }
    return new DecodedPublication(result);
  }

  /** Examine all repeated targets fields for budgets and identities, even if the tenant is invalid. */
  private static Targets targets(Node tenant) {
    try {
      List<NodeTuple> all = new ArrayList<>();
      int fields = 0;
      boolean validMappings = true;
      for (NodeTuple pair : mapping(tenant).getValue()) {
        if (pair.getKeyNode() instanceof ScalarNode key && Tag.STR.equals(key.getTag())
            && "targets".equals(key.getValue())) {
          fields++;
          try { all.addAll(mapping(pair.getValueNode()).getValue()); }
          catch (RuntimeException ignored) { validMappings = false; }
          if (all.size() > MAX_TARGETS) throw new ConfigUnavailableException();
        }
      }
      return new Targets(all, fields == 1 && validMappings);
    } catch (ConfigUnavailableException unavailable) { throw unavailable; }
    catch (RuntimeException ignored) { return new Targets(List.of(), false); }
  }

  private static void index(Map<String, List<Link>> index, String key, Link link) {
    index.computeIfAbsent(key, ignored -> new ArrayList<>()).add(link);
  }

  private static Set<String> possibleEndpoints(Node node) {
    Set<String> result = new HashSet<>();
    for (NodeTuple field : mapping(node).getValue()) {
      if (field.getKeyNode() instanceof ScalarNode key && Tag.STR.equals(key.getTag())
          && "endpoint".equals(key.getValue())) {
        attempt(() -> ApprovalConfigUri.parse(string(field.getValueNode(), 512)).endpoint()).ifPresent(result::add);
      }
    }
    return result;
  }

  private static void conflicts(Map<String, List<Link>> index, Set<Long> tenants, Set<NodeTuple> excluded) {
    for (List<Link> links : index.values()) {
      Set<NodeTuple> participants = Collections.newSetFromMap(new IdentityHashMap<>());
      Identity first = null;
      boolean conflict = false, uncertain = false;
      for (Link link : links) {
        if (!participants.add(link.pair())) continue;
        if (!link.certain()) uncertain = true;
        else if (first == null) first = link.identity();
        else if (!first.equals(link.identity())) conflict = true;
      }
      if (participants.size() < 2) continue;
      if (conflict || uncertain) excluded.addAll(participants);
      if (conflict) for (Link link : links) tenants.add(link.tenant());
    }
  }

  private static Map<String, PartialCandidate> partials(long tenant, List<NodeTuple> pairs, Set<String> deleted,
      Set<NodeTuple> excluded) {
    Map<String, Integer> keys = new HashMap<>(), refs = new HashMap<>();
    for (NodeTuple pair : pairs) {
      Optional<String> key = attempt(() -> string(pair.getKeyNode(), 128));
      Optional<String> ref = attempt(() -> string(oneField(pair.getValueNode(), "targetRef"), 128));
      // Unknown association can conceal a duplicate; do not expose any queryable partial.
      if (key.isEmpty() || ref.isEmpty()) return Map.of();
      keys.merge(key.get(), 1, Integer::sum); refs.merge(ref.get(), 1, Integer::sum);
    }
    Map<String, PartialCandidate> result = new LinkedHashMap<>();
    for (NodeTuple pair : pairs) {
      if (excluded.contains(pair)) continue;
      String key = string(pair.getKeyNode(), 128);
      Node node = pair.getValueNode();
      String ref = string(oneField(node, "targetRef"), 128);
      Optional<Long> claimed = attempt(() -> canonicalId(oneField(node, "tenantId")));
      if (!key.equals(ref) || keys.get(key) != 1 || refs.get(ref) != 1 || deleted.contains(key)
          || claimed.isEmpty() || claimed.get() != tenant) continue;
      var user = attempt(() -> canonicalId(oneField(node, "userId")));
      var channel = attempt(() -> { String v = string(oneField(node, "channel"), 32);
        ApprovalConfigValidation.channel(v); return v; });
      var uri = attempt(() -> {
        var v = ApprovalConfigUri.parse(string(oneField(node, "endpoint"), 512));
        if (!v.host().equals(ApprovalConfigUri.host(string(oneField(node, "allowedHost"), 253)))) throw invalid();
        return v;
      });
      var mode = attempt(() -> { String v = string(oneField(node, "authMode"), 64);
        ApprovalConfigValidation.mode(v); return v; });
      var protocol = attempt(() -> { String v = string(oneField(node, "authProtocol"), 64);
        ApprovalConfigValidation.protocol(v); return v; });
      result.put(key, new PartialCandidate(tenant, key, user.isPresent() ? OptionalLong.of(user.get()) : OptionalLong.empty(),
          channel, uri.map(ApprovalConfigUri.Canonical::endpoint), uri.map(ApprovalConfigUri.Canonical::host),
          uri.isPresent() ? OptionalInt.of(uri.get().port()) : OptionalInt.empty(), mode, protocol,
          field(node, "secretRef", 128), field(node, "secretVersion", 64), field(node, "ownershipProofRef", 128),
          field(node, "ownershipProofVersion", 64), field(node, "networkPolicyRef", 128),
          field(node, "networkPolicyVersion", 64)));
    }
    return result;
  }
  private static Optional<String> field(Node node, String name, int max) {
    return attempt(() -> string(oneField(node, name), max));
  }
  private static <T> Optional<T> attempt(Supplier<T> supplier) {
    try { return Optional.of(supplier.get()); } catch (RuntimeException ignored) { return Optional.empty(); }
  }
}
