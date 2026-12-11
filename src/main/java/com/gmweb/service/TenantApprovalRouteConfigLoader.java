package com.gmweb.service;

import static com.gmweb.service.UnauthorisedApprovalRoute.Error;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.StringReader;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.HexFormat;
import java.util.regex.Pattern;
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

/** Bounded, duplicate-preserving parser for this single configuration contract. */
final class TenantApprovalRouteConfigLoader {
  static final int MAX_BYTES = 1_048_576;
  static final int MAX_EVENTS = 50_000;
  static final int MAX_DEPTH = 8;
  static final int MAX_SCALAR = 512;
  static final int MAX_TENANTS = 64;
  static final int MAX_USERS = 100;
  static final int MAX_REVISION = 64;
  static final int MAX_TARGET_REF = 128;
  private static final Pattern DIGITS = Pattern.compile("[0-9]{1,19}");
  private static final Pattern TARGET = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._:-]{0,127}");

  record Tenant(boolean enabled, String revision, String contentVersion,
      List<UnauthorisedApprovalRoute.Binding> bindings) {
    Tenant { bindings = List.copyOf(bindings); }
  }
  record Entry(Tenant tenant, Error error) {
    static Entry invalid(Error error) { return new Entry(null, error); }
  }
  record Parsed(boolean enabled, Error error, Map<Long, Entry> tenants) {
    Parsed { tenants = Map.copyOf(tenants); }
    static Parsed invalid(Error error) { return new Parsed(false, error, Map.of()); }
  }
  private record Id(long value, boolean canonical) {}

  Parsed read(InputStream input) {
    try {
      String text = readBounded(input);
      preflight(text);
      LoaderOptions options = options();
      Node root = new Composer(parser(text, options), new Resolver(), options).getSingleNode();
      Map<String, Node> rootFields = fields(root, Set.of("legacyApprovalEvents"));
      Node section = rootFields.get("legacyApprovalEvents");
      if (section == null) return Parsed.invalid(Error.TOP_LEVEL_INVALID);
      Map<String, Node> config = fields(section, Set.of("enabled", "tenants"));
      boolean enabled = config.containsKey("enabled") && bool(config.get("enabled"));
      Map<Long, Entry> tenants = config.containsKey("tenants")
          ? tenants(config.get("tenants")) : Map.of();
      return new Parsed(enabled, Error.NONE, tenants);
    } catch (Fault fault) {
      return Parsed.invalid(fault.error);
    } catch (IOException failure) {
      return Parsed.invalid(Error.LOAD_FAILED);
    } catch (RuntimeException failure) {
      // Parser diagnostics can include source text; deliberately discard them.
      return Parsed.invalid(Error.INPUT_INVALID);
    }
  }

  private String readBounded(InputStream input) throws IOException {
    if (input == null) throw new Fault(Error.INPUT_INVALID);
    ByteArrayOutputStream bytes = new ByteArrayOutputStream();
    byte[] chunk = new byte[8192];
    int read, emptyReads = 0;
    while ((read = input.read(chunk)) != -1) {
      if (read == 0) {
        if (++emptyReads > 3) throw new Fault(Error.LOAD_FAILED);
        continue;
      }
      emptyReads = 0;
      if (read > MAX_BYTES - bytes.size()) throw new Fault(Error.INPUT_BUDGET);
      bytes.write(chunk, 0, read);
    }
    try {
      return StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
          .onUnmappableCharacter(CodingErrorAction.REPORT)
          .decode(ByteBuffer.wrap(bytes.toByteArray())).toString();
    } catch (CharacterCodingException failure) {
      throw new Fault(Error.INPUT_INVALID);
    }
  }

  private void preflight(String text) {
    Parser parser = parser(text, options());
    int count = 0, depth = 0, documents = 0;
    Event event;
    while ((event = parser.getEvent()) != null) {
      if (++count > MAX_EVENTS) throw new Fault(Error.INPUT_BUDGET);
      if (event instanceof DocumentStartEvent document) {
        if (++documents > 1 || document.getVersion() != null || document.getTags() != null)
          throw new Fault(Error.INPUT_INVALID);
      }
      if (event instanceof NodeEvent node && node.getAnchor() != null)
        throw new Fault(Error.INPUT_INVALID);
      if (event instanceof ScalarEvent scalar) {
        if (scalar.getTag() != null) throw new Fault(Error.INPUT_INVALID);
        if (scalar.getValue().length() > MAX_SCALAR) throw new Fault(Error.INPUT_BUDGET);
      }
      if (event instanceof CollectionStartEvent collection) {
        if (collection.getTag() != null) throw new Fault(Error.INPUT_INVALID);
        if (++depth > MAX_DEPTH) throw new Fault(Error.INPUT_BUDGET);
      } else if (event instanceof CollectionEndEvent) {
        depth--;
      }
    }
    if (documents != 1) throw new Fault(Error.INPUT_INVALID);
  }

  private static Parser parser(String text, LoaderOptions options) {
    return new ParserImpl(new StreamReader(new StringReader(text)), options);
  }

  private static LoaderOptions options() {
    LoaderOptions options = new LoaderOptions();
    options.setAllowDuplicateKeys(true); // inspect every original tuple before any map conversion
    options.setNestingDepthLimit(MAX_DEPTH);
    options.setCodePointLimit(MAX_BYTES);
    options.setMaxAliasesForCollections(0);
    return options;
  }

  private Map<Long, Entry> tenants(Node node) {
    MappingNode mapping = mapping(node);
    if (mapping.getValue().size() > MAX_TENANTS) throw new Fault(Error.TENANT_LIMIT);
    Map<Long, Entry> result = new LinkedHashMap<>();
    for (NodeTuple pair : mapping.getValue()) {
      Id id = id(pair.getKeyNode()); // unassignable tenant key closes the entire document
      if (!id.canonical() || result.containsKey(id.value())) {
        result.put(id.value(), Entry.invalid(Error.TENANT_INVALID));
        continue;
      }
      try {
        result.put(id.value(), new Entry(tenant(id.value(), pair.getValueNode()), Error.NONE));
      } catch (Fault fault) {
        result.put(id.value(), Entry.invalid(fault.error == Error.USER_LIMIT
            ? Error.USER_LIMIT : Error.TENANT_INVALID));
      }
    }
    return result;
  }

  private Tenant tenant(long tenantId, Node node) {
    Map<String, Node> values = fields(node, Set.of("enabled", "revision", "users"));
    boolean enabled = values.containsKey("enabled") && bool(values.get("enabled"));
    String revision = string(values.get("revision"), MAX_REVISION);
    List<UnauthorisedApprovalRoute.Binding> bindings = values.containsKey("users")
        ? users(tenantId, values.get("users")) : List.of();
    return new Tenant(enabled, revision, contentVersion(tenantId, enabled, revision, bindings), bindings);
  }

  private static String contentVersion(long tenantId, boolean enabled, String revision,
      List<UnauthorisedApprovalRoute.Binding> bindings) {
    try {
      MessageDigest digest = MessageDigest.getInstance("SHA-256");
      updateLong(digest, tenantId);
      digest.update((byte) (enabled ? 1 : 0));
      updateText(digest, revision);
      updateLong(digest, bindings.size());
      for (var binding : bindings) {
        updateLong(digest, binding.userId());
        updateText(digest, binding.targetRef());
        updateText(digest, binding.channel().name());
      }
      return HexFormat.of().formatHex(digest.digest());
    } catch (NoSuchAlgorithmException failure) {
      throw new IllegalStateException("SHA-256 unavailable");
    }
  }

  private static void updateText(MessageDigest digest, String text) {
    byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
    updateLong(digest, bytes.length);
    digest.update(bytes);
  }

  private static void updateLong(MessageDigest digest, long value) {
    digest.update(ByteBuffer.allocate(Long.BYTES).putLong(value).array());
  }

  private List<UnauthorisedApprovalRoute.Binding> users(long tenantId, Node node) {
    MappingNode mapping = mapping(node);
    if (mapping.getValue().size() > MAX_USERS) throw new Fault(Error.USER_LIMIT);
    Set<Long> seenUsers = new HashSet<>();
    Set<String> seenTargets = new HashSet<>();
    List<UnauthorisedApprovalRoute.Binding> bindings = new ArrayList<>();
    for (NodeTuple pair : mapping.getValue()) {
      Id id = id(pair.getKeyNode());
      if (!id.canonical() || !seenUsers.add(id.value())) throw new Fault(Error.TENANT_INVALID);
      Map<String, Node> values = fields(pair.getValueNode(), Set.of("targetRef", "channel"));
      String ref = string(values.get("targetRef"), MAX_TARGET_REF);
      if (!TARGET.matcher(ref).matches() || !seenTargets.add(ref))
        throw new Fault(Error.TENANT_INVALID);
      String channel = string(values.get("channel"), 32);
      UnauthorisedApprovalRoute.Channel type;
      try {
        type = UnauthorisedApprovalRoute.Channel.valueOf(channel);
      } catch (IllegalArgumentException failure) {
        throw new Fault(Error.TENANT_INVALID);
      }
      bindings.add(new UnauthorisedApprovalRoute.Binding(tenantId, id.value(), ref, type));
    }
    bindings.sort(Comparator.comparingLong(UnauthorisedApprovalRoute.Binding::userId));
    return bindings;
  }

  private static Map<String, Node> fields(Node node, Set<String> allowed) {
    Map<String, Node> fields = new HashMap<>();
    for (NodeTuple pair : mapping(node).getValue()) {
      if (!(pair.getKeyNode() instanceof ScalarNode key) || !Tag.STR.equals(key.getTag()))
        throw new Fault(Error.TOP_LEVEL_INVALID);
      String name = key.getValue();
      if (!allowed.contains(name) || fields.putIfAbsent(name, pair.getValueNode()) != null)
        throw new Fault(Error.TOP_LEVEL_INVALID);
    }
    return fields;
  }

  private static MappingNode mapping(Node node) {
    if (!(node instanceof MappingNode map) || !Tag.MAP.equals(map.getTag()))
      throw new Fault(Error.TOP_LEVEL_INVALID);
    return map;
  }

  private static boolean bool(Node node) {
    if (!(node instanceof ScalarNode scalar) || !Tag.BOOL.equals(scalar.getTag()))
      throw new Fault(Error.TOP_LEVEL_INVALID);
    if (scalar.getValue().equals("true")) return true;
    if (scalar.getValue().equals("false")) return false;
    throw new Fault(Error.TOP_LEVEL_INVALID);
  }

  private static String string(Node node, int limit) {
    if (!(node instanceof ScalarNode scalar) || !Tag.STR.equals(scalar.getTag()))
      throw new Fault(Error.TENANT_INVALID);
    String value = scalar.getValue();
    if (value.isBlank() || value.length() > limit) throw new Fault(Error.TENANT_INVALID);
    return value;
  }

  private static Id id(Node node) {
    if (!(node instanceof ScalarNode scalar)
        || !(Tag.STR.equals(scalar.getTag()) || Tag.INT.equals(scalar.getTag())))
      throw new Fault(Error.TOP_LEVEL_INVALID);
    String original = scalar.getValue();
    String digits = original.trim();
    if (!DIGITS.matcher(digits).matches()) throw new Fault(Error.TOP_LEVEL_INVALID);
    try {
      long value = Long.parseLong(digits);
      if (value <= 0) throw new Fault(Error.TOP_LEVEL_INVALID);
      return new Id(value, original.equals(Long.toString(value)));
    } catch (NumberFormatException failure) {
      throw new Fault(Error.TOP_LEVEL_INVALID);
    }
  }

  private static final class Fault extends RuntimeException {
    final Error error;
    Fault(Error error) { this.error = error; }
  }
}
