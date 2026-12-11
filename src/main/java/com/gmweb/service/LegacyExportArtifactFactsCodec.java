package com.gmweb.service;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeFormatterBuilder;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;

/**
 * Deterministic codec for {@link LegacyExportArtifactFacts} schema v1.
 *
 * <p>The canonical form is one UTF-8 JSON object. Schema objects keep the declared field order used
 * by {@link #encode}; the two controlled input trees ({@code generationRequest} and {@code
 * executionHints}) sort their keys with {@link String#compareTo} and preserve array order. Numbers
 * are canonical plain decimals ({@code 1} and {@code 1.0} are the same value), strings use minimal
 * RFC 8259 escaping, and {@code generatedAt} is a UTC instant with exactly nine fractional digits.
 *
 * <p>{@link #encode} returns the payload together with its SHA-256; the digest is not part of the
 * payload. {@link #decode} verifies the digest, parses with duplicate-key detection, enforces the
 * schema strictly, and re-encodes to reject a payload that is valid JSON but not the canonical form.
 * There is no development-time compatibility layer: an unknown {@code schemaVersion} or {@code
 * planVersion} fails closed instead of falling back to a default.
 *
 * <p>The codec is pure: it reads no repository, tenant context, request header, permission or
 * object store, and it never prints or embeds the payload in an error message.
 */
public final class LegacyExportArtifactFactsCodec {
  /**
   * Stored facts stay small: two input trees are bounded by the export request (8 KB) and 500 column
   * rules need roughly 100 KB, so 256 KB leaves headroom and still bounds every decode allocation.
   */
  public static final int MAX_PAYLOAD_BYTES = 262_144;

  private static final Set<String> TOP_KEYS =
      Set.of("schemaVersion", "identity", "definition", "generation", "scope", "projection", "content");
  private static final Set<String> IDENTITY_KEYS =
      Set.of("tenantId", "exportJobId", "queryKey", "format", "objectKey", "watermark");
  private static final Set<String> DEFINITION_KEYS =
      Set.of("id", "tenantId", "version", "queryKey", "sourceKind", "sourceRef", "specSha256");
  private static final Set<String> GENERATION_KEYS = Set.of("request", "hints", "generatedAt");
  private static final Set<String> SCOPE_KEYS =
      Set.of(
          "gameId",
          "environmentId",
          "zoneId",
          "environmentGameId",
          "zoneEnvironmentId",
          "zoneGameId");
  private static final Set<String> PROJECTION_KEYS =
      Set.of("columns", "planVersion", "rules", "planSha256");
  private static final Set<String> RULE_KEYS = Set.of("field", "effect", "pattern", "policyState");
  private static final Set<String> CONTENT_KEYS = Set.of("sha256", "length", "contentType");

  private static final DateTimeFormatter GENERATED_AT =
      new DateTimeFormatterBuilder()
          .appendPattern("uuuu-MM-dd'T'HH:mm:ss.SSSSSSSSS'Z'")
          .toFormatter(Locale.ROOT)
          .withZone(ZoneOffset.UTC);

  private LegacyExportArtifactFactsCodec() {}

  /** Encodes one facts value and its payload digest. */
  public static LegacyExportArtifactPayload encode(LegacyExportArtifactFacts facts) {
    if (facts == null) throw fail("facts are required");
    StringBuilder out = new StringBuilder(1024);
    int[] budget = {0};
    JsonObject root = new JsonObject(out, budget);
    root.field("schemaVersion", facts.schemaVersion());
    root.object(
        "identity",
        identity ->
            identity
                .field("tenantId", facts.identity().tenantId())
                .field("exportJobId", facts.identity().exportJobId())
                .field("queryKey", facts.identity().queryKey())
                .field("format", facts.identity().format())
                .field("objectKey", facts.identity().objectKey())
                .field("watermark", facts.identity().watermark()));
    root.object(
        "definition",
        definition ->
            definition
                .field("id", facts.definition().id())
                .field("tenantId", facts.definition().tenantId())
                .field("version", facts.definition().version())
                .field("queryKey", facts.definition().queryKey())
                .field("sourceKind", facts.definition().sourceKind().name())
                .field("sourceRef", facts.definition().sourceRef())
                .field("specSha256", facts.definition().specSha256()));
    root.object(
        "generation",
        generation ->
            generation
                .field("request", facts.generation().request())
                .field("hints", facts.generation().hints())
                .field("generatedAt", GENERATED_AT.format(facts.generation().generatedAt())));
    root.object(
        "scope",
        scope ->
            scope
                .field("gameId", facts.scope().scope().gameId())
                .field("environmentId", facts.scope().scope().environmentId())
                .field("zoneId", facts.scope().scope().zoneId())
                .field("environmentGameId", facts.scope().environmentGameId())
                .field("zoneEnvironmentId", facts.scope().zoneEnvironmentId())
                .field("zoneGameId", facts.scope().zoneGameId()));
    root.object(
        "projection",
        projection ->
            projection
                .field("columns", facts.projection().columns())
                .field("planVersion", facts.projection().planVersion())
                .field("rules", ruleObjects(facts.projection().rules()))
                .field("planSha256", facts.projection().planSha256()));
    root.object(
        "content",
        content ->
            content
                .field("sha256", facts.content().sha256())
                .field("length", facts.content().length())
                .field("contentType", facts.content().contentType()));
    root.end();
    byte[] payload = out.toString().getBytes(StandardCharsets.UTF_8);
    if (payload.length > MAX_PAYLOAD_BYTES) throw fail("payload exceeds the size limit");
    return new LegacyExportArtifactPayload(payload, ExportProjectionPlan.sha256(payload));
  }

  /** Decodes and fully validates one stored payload against its declared digest. */
  public static LegacyExportArtifactFacts decode(byte[] payload, String payloadSha256) {
    if (payload == null || payload.length == 0) throw fail("payload is required");
    if (payload.length > MAX_PAYLOAD_BYTES) throw fail("payload exceeds the size limit");
    LegacyExportArtifactFacts.requireSha256(payloadSha256, "payloadSha256");
    if (!MessageDigest.isEqual(
        ExportProjectionPlan.sha256(payload).getBytes(StandardCharsets.US_ASCII),
        payloadSha256.getBytes(StandardCharsets.US_ASCII)))
      throw fail("payloadSha256 does not match the payload");

    Map<String, Object> root = LegacyExportJson.parse(payload);
    int schemaVersion = requireInt(root, "schemaVersion", "payload");
    if (schemaVersion != LegacyExportArtifactFacts.SCHEMA_VERSION)
      throw fail("unsupported schemaVersion");
    requireKeys(root, "payload", TOP_KEYS);

    LegacyExportArtifactFacts.Identity identity = readIdentity(root);
    LegacyExportArtifactFacts.Definition definition = readDefinition(root);
    LegacyExportArtifactFacts.Generation generation = readGeneration(root);
    LegacyExportArtifactFacts.ArtifactScope scope = readScope(root);
    LegacyExportArtifactFacts.Projection projection = readProjection(root);
    LegacyExportArtifactFacts.Content content = readContent(root);

    LegacyExportArtifactFacts facts =
        new LegacyExportArtifactFacts(
            schemaVersion, identity, definition, generation, scope, projection, content);
    if (!Arrays.equals(encode(facts).copyPayload(), payload))
      throw fail("payload is not in canonical form");
    return facts;
  }

  /** Decodes the payload returned by {@link #encode}. */
  public static LegacyExportArtifactFacts decode(LegacyExportArtifactPayload payload) {
    if (payload == null) throw fail("payload is required");
    return decode(payload.copyPayload(), payload.sha256());
  }

  private static LegacyExportArtifactFacts.Identity readIdentity(Map<String, Object> root) {
    Map<String, Object> object = requireObject(root, "identity", "payload");
    requireKeys(object, "payload.identity", IDENTITY_KEYS);
    return new LegacyExportArtifactFacts.Identity(
        requireLong(object, "tenantId", "payload.identity"),
        requireLong(object, "exportJobId", "payload.identity"),
        requireString(object, "queryKey", "payload.identity"),
        requireString(object, "format", "payload.identity"),
        requireString(object, "objectKey", "payload.identity"),
        requireString(object, "watermark", "payload.identity"));
  }

  private static LegacyExportArtifactFacts.Definition readDefinition(Map<String, Object> root) {
    Map<String, Object> object = requireObject(root, "definition", "payload");
    requireKeys(object, "payload.definition", DEFINITION_KEYS);
    return new LegacyExportArtifactFacts.Definition(
        requireLong(object, "id", "payload.definition"),
        requireLong(object, "tenantId", "payload.definition"),
        requireLong(object, "version", "payload.definition"),
        requireString(object, "queryKey", "payload.definition"),
        sourceKind(requireString(object, "sourceKind", "payload.definition")),
        requireString(object, "sourceRef", "payload.definition"),
        requireString(object, "specSha256", "payload.definition"));
  }

  private static LegacyExportArtifactFacts.Generation readGeneration(Map<String, Object> root) {
    Map<String, Object> object = requireObject(root, "generation", "payload");
    requireKeys(object, "payload.generation", GENERATION_KEYS);
    return new LegacyExportArtifactFacts.Generation(
        requireObject(object, "request", "payload.generation"),
        requireObject(object, "hints", "payload.generation"),
        parseGeneratedAt(requireString(object, "generatedAt", "payload.generation")));
  }

  private static LegacyExportArtifactFacts.ArtifactScope readScope(Map<String, Object> root) {
    Map<String, Object> object = requireObject(root, "scope", "payload");
    requireKeys(object, "payload.scope", SCOPE_KEYS);
    LegacyArtifactScope scope =
        new LegacyArtifactScope(
            optionalLong(object, "gameId", "payload.scope"),
            optionalLong(object, "environmentId", "payload.scope"),
            optionalLong(object, "zoneId", "payload.scope"));
    return new LegacyExportArtifactFacts.ArtifactScope(
        scope,
        optionalLong(object, "environmentGameId", "payload.scope"),
        optionalLong(object, "zoneEnvironmentId", "payload.scope"),
        optionalLong(object, "zoneGameId", "payload.scope"));
  }

  private static LegacyExportArtifactFacts.Projection readProjection(Map<String, Object> root) {
    Map<String, Object> object = requireObject(root, "projection", "payload");
    requireKeys(object, "payload.projection", PROJECTION_KEYS);
    return new LegacyExportArtifactFacts.Projection(
        requireStringList(object, "columns", "payload.projection"),
        requireInt(object, "planVersion", "payload.projection"),
        requireRules(object, "rules", "payload.projection"),
        requireString(object, "planSha256", "payload.projection"));
  }

  private static LegacyExportArtifactFacts.Content readContent(Map<String, Object> root) {
    Map<String, Object> object = requireObject(root, "content", "payload");
    requireKeys(object, "payload.content", CONTENT_KEYS);
    return new LegacyExportArtifactFacts.Content(
        requireString(object, "sha256", "payload.content"),
        requireLong(object, "length", "payload.content"),
        requireString(object, "contentType", "payload.content"));
  }

  private static List<Map<String, Object>> ruleObjects(List<ExportColumnRule> rules) {
    List<Map<String, Object>> objects = new ArrayList<>(rules.size());
    for (ExportColumnRule rule : rules) {
      Map<String, Object> entry = new java.util.LinkedHashMap<>();
      entry.put("field", rule.field());
      entry.put("effect", rule.effect());
      entry.put("pattern", rule.pattern());
      entry.put("policyState", rule.policyState());
      objects.add(entry);
    }
    return objects;
  }

  private static List<ExportColumnRule> requireRules(
      Map<String, Object> object, String key, String field) {
    if (!(object.get(key) instanceof List<?> list))
      throw fail(field + "." + key + " must be an array");
    List<ExportColumnRule> rules = new ArrayList<>(list.size());
    for (Object element : list) {
      if (!(element instanceof Map<?, ?> raw)) throw fail(field + "." + key + " must hold objects");
      @SuppressWarnings("unchecked")
      Map<String, Object> rule = (Map<String, Object>) raw;
      requireKeys(rule, field + "." + key, RULE_KEYS);
      String name = requireString(rule, "field", field + "." + key);
      String effect = requireString(rule, "effect", field + "." + key);
      String pattern = optionalString(rule, "pattern", field + "." + key);
      String policyState = requireString(rule, "policyState", field + "." + key);
      if (!ExportColumnRule.CLEAR.equals(effect) && !ExportColumnRule.MASKED.equals(effect))
        throw fail(field + "." + key + " has an invalid effect");
      if (!ExportColumnRule.PRESENT.equals(policyState)
          && !ExportColumnRule.ABSENT.equals(policyState)
          && !ExportColumnRule.DISABLED.equals(policyState))
        throw fail(field + "." + key + " has an invalid policy state");
      if (ExportColumnRule.MASKED.equals(effect)
          && (pattern == null || !ExportColumnRule.PRESENT.equals(policyState)))
        throw fail(field + "." + key + " has an invalid masked rule");
      if (ExportColumnRule.CLEAR.equals(effect) && pattern != null)
        throw fail(field + "." + key + " has an invalid clear rule");
      rules.add(new ExportColumnRule(name, effect, pattern, policyState));
    }
    return rules;
  }

  private static List<String> requireStringList(
      Map<String, Object> object, String key, String field) {
    if (!(object.get(key) instanceof List<?> list))
      throw fail(field + "." + key + " must be an array");
    List<String> values = new ArrayList<>(list.size());
    for (Object element : list) {
      if (!(element instanceof String text))
        throw fail(field + "." + key + " must hold strings");
      values.add(text);
    }
    return values;
  }

  private static void requireKeys(Map<String, Object> object, String field, Set<String> expected) {
    for (String key : object.keySet())
      if (!expected.contains(key)) throw fail(field + " has an unknown field");
    for (String key : expected)
      if (!object.containsKey(key)) throw fail(field + " is missing a required field");
  }

  private static Map<String, Object> requireObject(
      Map<String, Object> object, String key, String field) {
    if (!(object.get(key) instanceof Map<?, ?> raw))
      throw fail(field + "." + key + " must be an object");
    @SuppressWarnings("unchecked")
    Map<String, Object> nested = (Map<String, Object>) raw;
    return nested;
  }

  private static String requireString(Map<String, Object> object, String key, String field) {
    if (!(object.get(key) instanceof String text))
      throw fail(field + "." + key + " must be a string");
    return text;
  }

  private static String optionalString(Map<String, Object> object, String key, String field) {
    Object value = object.get(key);
    if (value == null) return null;
    if (!(value instanceof String text)) throw fail(field + "." + key + " must be a string");
    return text;
  }

  private static long requireLong(Map<String, Object> object, String key, String field) {
    if (!(object.get(key) instanceof java.math.BigDecimal number))
      throw fail(field + "." + key + " must be a number");
    try {
      return number.longValueExact();
    } catch (ArithmeticException e) {
      throw fail(field + "." + key + " must be an integer");
    }
  }

  private static Long optionalLong(Map<String, Object> object, String key, String field) {
    Object value = object.get(key);
    if (value == null) return null;
    if (!(value instanceof java.math.BigDecimal number))
      throw fail(field + "." + key + " must be a number");
    try {
      return number.longValueExact();
    } catch (ArithmeticException e) {
      throw fail(field + "." + key + " must be an integer");
    }
  }

  private static int requireInt(Map<String, Object> object, String key, String field) {
    long value = requireLong(object, key, field);
    if (value < Integer.MIN_VALUE || value > Integer.MAX_VALUE)
      throw fail(field + "." + key + " is out of range");
    return (int) value;
  }

  private static QuerySourceKind sourceKind(String value) {
    return switch (value) {
      case "JPA" -> QuerySourceKind.JPA;
      case "SQL_READONLY" -> QuerySourceKind.SQL_READONLY;
      case "HTTP_JSON" -> QuerySourceKind.HTTP_JSON;
      default -> throw fail("sourceKind must be a canonical source kind");
    };
  }

  private static Instant parseGeneratedAt(String text) {
    Instant value;
    try {
      value = Instant.parse(text);
    } catch (DateTimeParseException e) {
      throw fail("generatedAt must be a canonical instant");
    }
    if (!GENERATED_AT.format(value).equals(text))
      throw fail("generatedAt must be a canonical instant");
    return value;
  }

  private static LegacyExportArtifactFactsException fail(String reason) {
    return new LegacyExportArtifactFactsException(reason);
  }

  /** Declared-order object writer for schema fields; nested input trees use the sorted writer. */
  private static final class JsonObject {
    private final StringBuilder out;
    private final int[] budget;
    private boolean first = true;

    JsonObject(StringBuilder out, int[] budget) {
      this(out, budget, false);
      LegacyExportJson.raw(out, "{", budget);
    }

    private JsonObject(StringBuilder out, int[] budget, boolean opened) {
      this.out = out;
      this.budget = budget;
    }

    JsonObject field(String name, Object value) {
      if (!first) LegacyExportJson.raw(out, ",", budget);
      first = false;
      LegacyExportJson.writeString(out, name, budget);
      LegacyExportJson.raw(out, ":", budget);
      LegacyExportJson.write(out, value, budget);
      return this;
    }

    JsonObject object(String name, Consumer<JsonObject> body) {
      if (!first) LegacyExportJson.raw(out, ",", budget);
      first = false;
      LegacyExportJson.writeString(out, name, budget);
      LegacyExportJson.raw(out, ":{", budget);
      body.accept(new JsonObject(out, budget, true));
      LegacyExportJson.raw(out, "}", budget);
      return this;
    }

    void end() {
      LegacyExportJson.raw(out, "}", budget);
    }
  }
}
