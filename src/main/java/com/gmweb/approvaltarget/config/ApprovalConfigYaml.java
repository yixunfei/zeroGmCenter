package com.gmweb.approvaltarget.config;

import static com.gmweb.approvaltarget.config.ApprovalConfigValues.*;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.StringReader;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.composer.Composer;
import org.yaml.snakeyaml.events.CollectionEndEvent;
import org.yaml.snakeyaml.events.CollectionStartEvent;
import org.yaml.snakeyaml.events.DocumentStartEvent;
import org.yaml.snakeyaml.events.Event;
import org.yaml.snakeyaml.events.NodeEvent;
import org.yaml.snakeyaml.events.ScalarEvent;
import org.yaml.snakeyaml.nodes.MappingNode;
import org.yaml.snakeyaml.nodes.Node;
import org.yaml.snakeyaml.nodes.NodeTuple;
import org.yaml.snakeyaml.nodes.ScalarNode;
import org.yaml.snakeyaml.nodes.Tag;
import org.yaml.snakeyaml.parser.Parser;
import org.yaml.snakeyaml.parser.ParserImpl;
import org.yaml.snakeyaml.reader.StreamReader;
import org.yaml.snakeyaml.resolver.Resolver;

/** Bounded input and event preflight precede composition; original mapping tuples are retained. */
public final class ApprovalConfigYaml {
  public static final int MAX_BYTES = 1_048_576, MAX_EVENTS = 50_000, MAX_DEPTH = 8, MAX_SCALAR = 512;
  public static final int MAX_TENANTS = 64, MAX_TARGETS = 100;
  static final Set<String> ROOT = Set.of("schemaVersion", "tenants");
  static final Set<String> TENANT = Set.of("enabled", "revision", "targets");
  static final Set<String> TARGET = Set.of("tenantId", "userId", "targetRef", "channel",
      "endpoint", "allowedHost", "secretRef", "secretVersion", "authMode", "authProtocol",
      "ownershipProofRef", "ownershipProofVersion", "networkPolicyRef", "networkPolicyVersion");

  public enum Error {
    NONE, LOAD_FAILED, INPUT_INVALID, INPUT_BUDGET, TENANT_INVALID, CONFLICT;
    @Override public String toString() { return "ConfigYamlError"; }
  }
  public record Entry(ConfigBinding binding, Error error) {
    static Entry invalid(Error error) { return new Entry(null, error); }
    @Override public String toString() { return "ConfigYamlEntry"; }
  }
  public record Parsed(Error error, Map<Long, Entry> tenants) {
    public Parsed {
      try {
        if (error == null || tenants == null || tenants.size() > MAX_TENANTS) throw new ConfigValueException();
        tenants = Map.copyOf(tenants);
      } catch (RuntimeException ignored) { throw new ConfigValueException(); }
    }
    static Parsed invalid(Error error) { return new Parsed(error, Map.of()); }
    @Override public String toString() { return "ApprovalConfigYaml.Parsed"; }
  }
  record Id(long value, boolean canonical) {
    @Override public String toString() { return "ApprovalConfigYaml.Id"; }
  }
  record Owner(long tenant, long user) {
    @Override public String toString() { return "ApprovalConfigYaml.Owner"; }
  }

  public static Parsed read(InputStream input) {
    String text;
    try {
      text = readBounded(input);
    } catch (Fault fault) {
      return Parsed.invalid(fault.error);
    } catch (IOException | RuntimeException failure) {
      // An input source that cannot be read does not prove the content is malformed.
      return Parsed.invalid(Error.LOAD_FAILED);
    }
    try {
      return parseTenants(tenantNodes(text));
    } catch (Fault fault) {
      return Parsed.invalid(fault.error);
    } catch (RuntimeException failure) {
      // SnakeYAML exceptions can contain the input; never propagate their text or cause.
      return Parsed.invalid(Error.INPUT_INVALID);
    }
  }

  static Node tenantNodes(String text) {
    preflight(text);
    LoaderOptions options = options();
    Node root = new Composer(parser(text, options), new Resolver(), options).getSingleNode();
    Map<String, Node> fields = fields(root, ROOT);
    if (!fields.keySet().equals(ROOT) || !(fields.get("schemaVersion") instanceof ScalarNode version)
        || !Tag.INT.equals(version.getTag()) || !"1".equals(version.getValue())) throw invalid();
    return fields.get("tenants");
  }

  static String fingerprint(long tenantId, boolean enabled, String revision, Map<String, ConfigCandidate> values) {
    return ApprovalConfigFingerprint.compute(tenantId, enabled, revision, values.values().stream().map(c ->
        new ApprovalConfigFingerprint.Candidate(c.tenantId(), c.userId(), c.targetRef(), c.channel(),
            c.canonicalEndpoint(), c.canonicalHost(), c.port(), c.authMode(), c.authProtocol(), c.secretRef(),
            c.secretVersion(), c.ownershipProofRef(), c.ownershipProofVersion(), c.networkPolicyRef(),
            c.networkPolicyVersion())).toList());
  }

  static String readBounded(InputStream input) throws IOException {
    if (input == null) throw invalid();
    ByteArrayOutputStream output = new ByteArrayOutputStream();
    byte[] chunk = new byte[8192];
    int zeroReads = 0;
    while (true) {
      int n = input.read(chunk, 0, Math.min(chunk.length, MAX_BYTES + 1 - output.size()));
      if (n < 0) break;
      if (n == 0) { if (++zeroReads > 3) throw new IOException(); continue; }
      zeroReads = 0;
      if (n > MAX_BYTES - output.size()) throw new Fault(Error.INPUT_BUDGET);
      output.write(chunk, 0, n);
    }
    try {
      return StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
          .onUnmappableCharacter(CodingErrorAction.REPORT)
          .decode(ByteBuffer.wrap(output.toByteArray())).toString();
    } catch (CharacterCodingException failure) { throw invalid(); }
  }

  static void preflight(String text) {
    Parser parser = parser(text, options());
    int count = 0, depth = 0, documents = 0;
    Event event;
    while ((event = parser.getEvent()) != null) {
      if (++count > MAX_EVENTS) throw new Fault(Error.INPUT_BUDGET);
      if (event instanceof DocumentStartEvent document
          && (++documents > 1 || document.getVersion() != null || document.getTags() != null))
        throw invalid();
      if (event instanceof NodeEvent node && node.getAnchor() != null) throw invalid();
      if (event instanceof ScalarEvent scalar) {
        if (scalar.getTag() != null) throw invalid();
        if (scalar.getValue().length() > MAX_SCALAR) throw new Fault(Error.INPUT_BUDGET);
      }
      if (event instanceof CollectionStartEvent collection) {
        if (collection.getTag() != null) throw invalid();
        if (++depth > MAX_DEPTH) throw new Fault(Error.INPUT_BUDGET);
      } else if (event instanceof CollectionEndEvent) depth--;
    }
    if (documents != 1) throw invalid();
  }

  static Parser parser(String text, LoaderOptions options) {
    return new ParserImpl(new StreamReader(new StringReader(text)), options);
  }
  static LoaderOptions options() {
    LoaderOptions options = new LoaderOptions();
    options.setAllowDuplicateKeys(true);
    options.setNestingDepthLimit(MAX_DEPTH);
    options.setCodePointLimit(MAX_BYTES);
    options.setMaxAliasesForCollections(0);
    return options;
  }

  static Parsed parseTenants(Node node) {
    List<NodeTuple> pairs = mapping(node).getValue();
    if (pairs.size() > MAX_TENANTS) throw new Fault(Error.INPUT_BUDGET);
    Map<Long, Entry> result = new LinkedHashMap<>();
    Map<String, Owner> endpoints = new HashMap<>(), refs = new HashMap<>();
    Set<Long> localConflicts = new java.util.HashSet<>();
    for (NodeTuple pair : pairs) {
      if (!(pair.getKeyNode() instanceof ScalarNode key) || !Tag.STR.equals(key.getTag())) throw invalid();
      Id id = id(pair.getKeyNode()); // unassignable tenant keys invalidate the entire document
      try {
        scanIdentity(id.value(), pair.getValueNode(), endpoints, refs, localConflicts);
      } catch (Fault fault) {
        if (fault.error == Error.CONFLICT || pairs.size() > 1) throw fault.error == Error.CONFLICT
            ? fault : invalid(); // cannot rule out another tenant being affected
      }
      if (!id.canonical() || result.containsKey(id.value())) {
        result.put(id.value(), Entry.invalid(Error.TENANT_INVALID));
        continue;
      }
      try {
        result.put(id.value(), new Entry(tenant(id.value(), pair.getValueNode(), Set.of()), Error.NONE));
      } catch (RuntimeException failure) {
        result.put(id.value(), Entry.invalid(Error.TENANT_INVALID));
      }
    }
    localConflicts.forEach(id -> result.put(id, Entry.invalid(Error.CONFLICT)));
    return new Parsed(Error.NONE, result);
  }

  /* Index identities even when another field of that tenant is invalid; otherwise a conflicting
     valid tenant might escape. If the identity itself is ambiguous, the multi-tenant file closes. */
  static void scanIdentity(long tenant, Node node, Map<String, Owner> endpoints,
      Map<String, Owner> refs, Set<Long> localConflicts) {
    Node targetsNode = oneField(node, "targets");
    for (NodeTuple pair : mapping(targetsNode).getValue()) {
      String key = string(pair.getKeyNode(), 128);
      Node value = pair.getValueNode();
      long user = canonicalId(oneField(value, "userId"));
      String ref = string(oneField(value, "targetRef"), 128);
      String endpoint;
      try {
        endpoint = ApprovalConfigUri.parse(string(oneField(value, "endpoint"), 512)).endpoint();
      } catch (RuntimeException failure) { throw invalid(); }
      Owner owner = new Owner(tenant, user);
      conflict(endpoints, endpoint, owner, localConflicts);
      conflict(refs, key, owner, localConflicts);
      conflict(refs, ref, owner, localConflicts);
    }
  }

  static void conflict(Map<String, Owner> seen, String key, Owner owner, Set<Long> local) {
    Owner previous = seen.putIfAbsent(key, owner);
    if (previous == null || previous.equals(owner)) return;
    if (previous.tenant() != owner.tenant()) throw new Fault(Error.CONFLICT);
    local.add(owner.tenant());
  }

  static Node oneField(Node node, String name) {
    Node found = null;
    for (NodeTuple pair : mapping(node).getValue()) {
      if (pair.getKeyNode() instanceof ScalarNode key && Tag.STR.equals(key.getTag())
          && name.equals(key.getValue())) {
        if (found != null) throw invalid();
        found = pair.getValueNode();
      }
    }
    if (found == null) throw invalid();
    return found;
  }

  static ConfigBinding tenant(long tenantId, Node node, Set<String> tombstones) {
    Map<String, Node> fields = fields(node, TENANT);
    if (!fields.keySet().equals(TENANT)) throw invalid();
    boolean enabled = bool(fields.get("enabled"));
    String revision = string(fields.get("revision"), 64);
    List<NodeTuple> pairs = mapping(fields.get("targets")).getValue();
    if (pairs.size() > MAX_TARGETS) throw invalid();
    Map<String, ConfigCandidate> targets = new LinkedHashMap<>();
    for (NodeTuple pair : pairs) {
      String ref = string(pair.getKeyNode(), 128);
      var candidate = target(tenantId, ref, pair.getValueNode());
      if (targets.putIfAbsent(ref, candidate) != null) throw invalid();
    }
    String fingerprint = fingerprint(tenantId, enabled, revision, targets);
    return new ConfigBinding(1, tenantId, enabled, revision, fingerprint, targets, tombstones);
  }

  static ConfigCandidate target(long tenantId, String key, Node node) {
    Map<String, Node> f = fields(node, TARGET);
    if (!f.keySet().equals(TARGET) || canonicalId(f.get("tenantId")) != tenantId) throw invalid();
    long user = canonicalId(f.get("userId"));
    String ref = string(f.get("targetRef"), 128), channel = string(f.get("channel"), 32);
    if (!key.equals(ref) || !(channel.equals("PRIVATE_IM") || channel.equals("PRIVATE_WEBHOOK"))) throw invalid();
    var uri = ApprovalConfigUri.parse(string(f.get("endpoint"), 512));
    if (!uri.host().equals(ApprovalConfigUri.host(string(f.get("allowedHost"), 253)))) throw invalid();
    String mode = string(f.get("authMode"), 64), protocol = string(f.get("authProtocol"), 64);
    if (!mode.equals("BEARER") || !protocol.equals("BEARER_V1")) throw invalid();
    return new ConfigCandidate(tenantId, user, ref, channel, uri.endpoint(), uri.host(),
        uri.port(), mode, protocol, string(f.get("secretRef"), 128), string(f.get("secretVersion"), 64),
        string(f.get("ownershipProofRef"), 128), string(f.get("ownershipProofVersion"), 64),
        string(f.get("networkPolicyRef"), 128), string(f.get("networkPolicyVersion"), 64));
  }

  static Map<String, Node> fields(Node node, Set<String> allowed) {
    Map<String, Node> result = new HashMap<>();
    for (NodeTuple pair : mapping(node).getValue()) {
      if (!(pair.getKeyNode() instanceof ScalarNode key) || !Tag.STR.equals(key.getTag())
          || !allowed.contains(key.getValue()) || result.putIfAbsent(key.getValue(), pair.getValueNode()) != null)
        throw invalid();
    }
    return result;
  }
  static MappingNode mapping(Node node) {
    if (!(node instanceof MappingNode map) || !Tag.MAP.equals(map.getTag())) throw invalid();
    return map;
  }
  static boolean bool(Node node) {
    if (!(node instanceof ScalarNode scalar) || !Tag.BOOL.equals(scalar.getTag())) throw invalid();
    if ("true".equals(scalar.getValue())) return true;
    if ("false".equals(scalar.getValue())) return false;
    throw invalid();
  }
  static String string(Node node, int max) {
    if (!(node instanceof ScalarNode scalar) || !Tag.STR.equals(scalar.getTag())) throw invalid();
    String value = scalar.getValue();
    // codePoints combines valid surrogate pairs; any remaining surrogate is unpaired.
    if (value.isEmpty() || value.length() > max
        || value.codePoints().anyMatch(c -> (c >= Character.MIN_SURROGATE && c <= Character.MAX_SURROGATE)
            || Character.isWhitespace(c) || Character.isSpaceChar(c) || Character.isISOControl(c))
        || !Normalizer.isNormalized(value, Normalizer.Form.NFC)) throw invalid();
    return value;
  }
  static long canonicalId(Node node) {
    if (!(node instanceof ScalarNode scalar) || !Tag.INT.equals(scalar.getTag())) throw invalid();
    Id id = id(node);
    if (!id.canonical()) throw invalid();
    return id.value();
  }
  static Id id(Node node) {
    if (!(node instanceof ScalarNode scalar) || !(Tag.STR.equals(scalar.getTag()) || Tag.INT.equals(scalar.getTag()))
        || !scalar.getValue().matches("[0-9]{1,19}")) throw invalid();
    try {
      long value = Long.parseLong(scalar.getValue());
      if (value <= 0) throw invalid();
      return new Id(value, scalar.getValue().equals(Long.toString(value)));
    } catch (NumberFormatException failure) { throw invalid(); }
  }
  static Fault invalid() { return new Fault(Error.INPUT_INVALID); }
  static final class Fault extends RuntimeException {
    final Error error;
    Fault(Error error) { super("CONFIG_INVALID", null, false, false); this.error = error; }
    @Override public String toString() { return "ConfigYamlFault"; }
  }
}
