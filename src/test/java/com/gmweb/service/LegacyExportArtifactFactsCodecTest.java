package com.gmweb.service;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.security.MessageDigest;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * Canonical encoding and strict decoding for artifact facts v1.
 *
 * <p>The known vector is written by hand and its digest is recomputed with a short independent
 * {@link MessageDigest} helper, so encode and decode never certify each other.
 */
class LegacyExportArtifactFactsCodecTest {
  private static final String SPEC_SHA =
      "0f1e2d3c4b5a69788796a5b4c3d2e1f00f1e2d3c4b5a69788796a5b4c3d2e1f0";
  private static final String CONTENT_SHA =
      "fcff756f30f91ad315c254426eee94f177c609ef3d1a7388897482625908ea6b";
  private static final String PLAN_SHA =
      "7e8c3e8a07daf6461c99d5719c2d3df9d91290a1169af5e6a3169022806cbf30";
  private static final String VECTOR_SHA =
      "e7ba34616a93e94f7fac9eb0ed463bac1d1997dac6aec9f925cb4dc6c61463c4";
  private static final Instant GENERATED_AT = Instant.parse("2026-10-28T03:22:00.123456789Z");
  private static final byte[] VECTOR_DOCUMENT = "id,name\r\n1,alice\r\n".getBytes(UTF_8);

  private static final String VECTOR_PAYLOAD =
      "{\"schemaVersion\":1,\"identity\":{\"tenantId\":1,\"exportJobId\":7,\"queryKey\":\"audit-logs\","
          + "\"format\":\"CSV\",\"objectKey\":\"exports/1/7-x.csv\",\"watermark\":\"tenant-1-export-7\"},"
          + "\"definition\":{\"id\":3,\"tenantId\":1,\"version\":0,\"queryKey\":\"audit-logs\","
          + "\"sourceKind\":\"JPA\",\"sourceRef\":\"audit-logs\",\"specSha256\":\""
          + SPEC_SHA
          + "\"},\"generation\":{\"request\":{\"a\":true,\"z\":1},\"hints\":{\"page\":1,\"pageSize\":50},"
          + "\"generatedAt\":\"2026-10-28T03:22:00.123456789Z\"},\"scope\":{\"gameId\":null,"
          + "\"environmentId\":null,\"zoneId\":null,\"environmentGameId\":null,"
          + "\"zoneEnvironmentId\":null,\"zoneGameId\":null},\"projection\":{\"columns\":[\"action\"],"
          + "\"planVersion\":1,\"rules\":[{\"effect\":\"CLEAR\",\"field\":\"action\",\"pattern\":null,"
          + "\"policyState\":\"PRESENT\"}],\"planSha256\":\""
          + PLAN_SHA
          + "\"},\"content\":{\"sha256\":\""
          + CONTENT_SHA
          + "\",\"length\":18,\"contentType\":\"text/csv\"}}";

  @Test
  void usesTheIndependentKnownVector() {
    LegacyExportArtifactFacts facts = vectorFacts();
    assertThat(facts.plan().planSha256()).isEqualTo(PLAN_SHA);

    LegacyExportArtifactPayload encoded = LegacyExportArtifactFactsCodec.encode(facts);
    assertThat(new String(encoded.copyPayload(), UTF_8)).isEqualTo(VECTOR_PAYLOAD);
    assertThat(encoded.length()).isEqualTo(VECTOR_PAYLOAD.length());
    assertThat(encoded.sha256()).isEqualTo(VECTOR_SHA);
    assertThat(sha256Hex(VECTOR_PAYLOAD.getBytes(UTF_8))).isEqualTo(VECTOR_SHA);
    assertThat(LegacyExportArtifactFactsCodec.decode(encoded)).isEqualTo(facts);
  }

  @Test
  void roundTripsCsvAndJsonFactsFromRealDocumentBytes() {
    List<String> columns = List.of("action", "phone");
    List<ExportColumnRule> rules = List.of(clear("action"), masked("phone", "PHONE"));
    List<Map<String, Object>> rows =
        List.of(Map.of("action", "kept", "phone", "13800138000"));

    byte[] csv = ExportDocument.encode("CSV", columns, rows, "tenant-1-export-7");
    LegacyExportArtifactFacts csvFacts =
        facts("CSV", "text/csv", columns, rules, csv);
    assertThat(csvFacts.content().sha256()).isEqualTo(sha256Hex(csv));
    assertThat(csvFacts.content().length()).isEqualTo(csv.length);

    byte[] json = ExportDocument.encode("JSON", columns, rows, "tenant-1-export-7");
    LegacyExportArtifactFacts jsonFacts =
        facts("JSON", "application/json", columns, rules, json);

    for (LegacyExportArtifactFacts facts : List.of(csvFacts, jsonFacts)) {
      LegacyExportArtifactPayload payload = LegacyExportArtifactFactsCodec.encode(facts);
      LegacyExportArtifactFacts decoded =
          LegacyExportArtifactFactsCodec.decode(payload.copyPayload(), payload.sha256());
      assertThat(decoded).isEqualTo(facts);
      assertThat(decoded.generation().generatedAt()).isEqualTo(GENERATED_AT);
      assertThat(decoded.generation().generatedAt().getNano()).isEqualTo(123456789);
      assertThat(LegacyExportArtifactFactsCodec.encode(decoded).copyPayload())
          .isEqualTo(payload.copyPayload());
    }
  }

  @Test
  void encodesEverySourceKindAndTenantOneFallback() {
    for (QuerySourceKind kind : QuerySourceKind.values()) {
      LegacyExportArtifactFacts facts =
          withDefinition(withIdentityTenant(vectorFacts(), 2L), kind, 1L, 0L);
      LegacyExportArtifactFacts decoded = roundTrip(facts);
      assertThat(decoded.definition().sourceKind()).isEqualTo(kind);
      assertThat(decoded.definition().tenantId()).isEqualTo(1L);
      assertThat(decoded.definition().version()).isZero();
      assertThat(decoded.identity().tenantId()).isEqualTo(2L);
    }
  }

  @Test
  void keepsArrayOrderButIgnoresObjectKeyOrder() {
    Map<String, Object> first = new LinkedHashMap<>();
    first.put("b", 2);
    first.put("a", 1);
    Map<String, Object> second = new LinkedHashMap<>();
    second.put("a", 1);
    second.put("b", 2);

    LegacyExportArtifactPayload left = LegacyExportArtifactFactsCodec.encode(withRequest(first));
    LegacyExportArtifactPayload right = LegacyExportArtifactFactsCodec.encode(withRequest(second));
    assertThat(left.copyPayload()).isEqualTo(right.copyPayload());
    assertThat(left.sha256()).isEqualTo(right.sha256());

    LegacyExportArtifactPayload ascending =
        LegacyExportArtifactFactsCodec.encode(withRequest(Map.of("a", List.of(1, 2))));
    LegacyExportArtifactPayload descending =
        LegacyExportArtifactFactsCodec.encode(withRequest(Map.of("a", List.of(2, 1))));
    assertThat(ascending.sha256()).isNotEqualTo(descending.sha256());
  }

  @Test
  void normalizesNumbersBeforeHashing() {
    LegacyExportArtifactPayload integral =
        LegacyExportArtifactFactsCodec.encode(withRequest(Map.of("n", 1)));
    LegacyExportArtifactPayload decimal =
        LegacyExportArtifactFactsCodec.encode(withRequest(Map.of("n", 1.0d)));
    LegacyExportArtifactPayload padded =
        LegacyExportArtifactFactsCodec.encode(withRequest(Map.of("n", new java.math.BigDecimal("1.00"))));
    assertThat(decimal.sha256()).isEqualTo(integral.sha256());
    assertThat(padded.sha256()).isEqualTo(integral.sha256());
    assertThat(new String(integral.copyPayload(), UTF_8)).contains("\"n\":1}");

    LegacyExportArtifactPayload floatValue =
        LegacyExportArtifactFactsCodec.encode(withRequest(Map.of("n", 0.1f)));
    assertThat(new String(floatValue.copyPayload(), UTF_8)).contains("\"n\":0.1}");
  }

  @Test
  void rejectsLoneSurrogatesInSchemaStrings() {
    LegacyExportArtifactFacts base = vectorFacts();
    LegacyExportArtifactFacts broken =
        new LegacyExportArtifactFacts(
            base.schemaVersion(),
            new LegacyExportArtifactFacts.Identity(
                1L, 7L, "audit-logs", "CSV", "exports/\uD800", "tenant-1-export-7"),
            base.definition(),
            base.generation(),
            base.scope(),
            base.projection(),
            base.content());
    assertThatThrownBy(() -> LegacyExportArtifactFactsCodec.encode(broken))
        .isInstanceOf(LegacyExportArtifactFactsException.class)
        .hasMessageContaining("unpaired surrogate");
  }

  @Test
  void escapesControlCharactersAndKeepsNonAscii() {
    String value = "a" + (char) 1 + "b\u00e9";
    LegacyExportArtifactFacts facts = withRequest(Map.of("s", value));
    LegacyExportArtifactPayload payload = LegacyExportArtifactFactsCodec.encode(facts);
    assertThat(new String(payload.copyPayload(), UTF_8)).contains("\"s\":\"a\\u0001b\u00e9\"");
    assertThat(LegacyExportArtifactFactsCodec.decode(payload)).isEqualTo(facts);
  }

  @Test
  void rejectsTamperedPayloadAndWrongDigest() {
    byte[] canonical = VECTOR_PAYLOAD.getBytes(UTF_8);
    assertThatThrownBy(
            () ->
                LegacyExportArtifactFactsCodec.decode(
                    tamper(VECTOR_PAYLOAD, "audit-logs", "audit-logz").getBytes(UTF_8), VECTOR_SHA))
        .isInstanceOf(LegacyExportArtifactFactsException.class)
        .hasMessageContaining("payloadSha256 does not match the payload");
    assertThatThrownBy(() -> LegacyExportArtifactFactsCodec.decode(canonical, "0".repeat(64)))
        .isInstanceOf(LegacyExportArtifactFactsException.class)
        .hasMessageContaining("payloadSha256 does not match the payload");
    assertThatThrownBy(() -> LegacyExportArtifactFactsCodec.decode(null, VECTOR_SHA))
        .isInstanceOf(LegacyExportArtifactFactsException.class)
        .hasMessageContaining("payload is required");
    assertThatThrownBy(() -> LegacyExportArtifactFactsCodec.decode(new byte[0], VECTOR_SHA))
        .isInstanceOf(LegacyExportArtifactFactsException.class)
        .hasMessageContaining("payload is required");
    assertThatThrownBy(
            () ->
                LegacyExportArtifactFactsCodec.decode(
                    new byte[LegacyExportArtifactFactsCodec.MAX_PAYLOAD_BYTES + 1], VECTOR_SHA))
        .isInstanceOf(LegacyExportArtifactFactsException.class)
        .hasMessageContaining("payload exceeds the size limit");
    assertThatThrownBy(() -> LegacyExportArtifactFactsCodec.decode(canonical, "A".repeat(64)))
        .isInstanceOf(LegacyExportArtifactFactsException.class)
        .hasMessageContaining("payloadSha256 must be 64 lowercase hex");
  }

  @Test
  void rejectsNonCanonicalJsonEvenWithAValidDigest() {
    String spaced = tamper(VECTOR_PAYLOAD, "\"schemaVersion\":1", "\"schemaVersion\": 1");
    assertPayloadRejected(spaced, "payload is not in canonical form");

    String decimalVersion = tamper(VECTOR_PAYLOAD, "\"schemaVersion\":1", "\"schemaVersion\":1.0");
    assertPayloadRejected(decimalVersion, "payload is not in canonical form");
  }

  @Test
  void rejectsUnknownAndMissingFields() {
    assertPayloadRejected(
        tamper(VECTOR_PAYLOAD, "\"identity\":{", "\"identity\":{\"extra\":1,"), "unknown field");
    assertPayloadRejected(
        tamper(VECTOR_PAYLOAD, ",\"watermark\":\"tenant-1-export-7\"", ""),
        "missing a required field");
  }

  @Test
  void rejectsUnknownVersionsAndEnums() {
    assertPayloadRejected(
        tamper(VECTOR_PAYLOAD, "\"schemaVersion\":1", "\"schemaVersion\":2"),
        "unsupported schemaVersion");
    assertPayloadRejected(
        tamper(VECTOR_PAYLOAD, "\"planVersion\":1", "\"planVersion\":2"),
        "planVersion must be the current version");
    assertPayloadRejected(
        tamper(VECTOR_PAYLOAD, "\"sourceKind\":\"JPA\"", "\"sourceKind\":\"jpa\""),
        "canonical source kind");
    assertPayloadRejected(
        tamper(VECTOR_PAYLOAD, "\"sourceKind\":\"JPA\"", "\"sourceKind\":\"ORACLE\""),
        "canonical source kind");
    assertPayloadRejected(
        tamper(VECTOR_PAYLOAD, "\"format\":\"CSV\"", "\"format\":\"XML\""),
        "format must be CSV or JSON");
  }

  @Test
  void rejectsDuplicateKeysTrailingContentAndTruncation() {
    assertPayloadRejected(
        tamper(VECTOR_PAYLOAD, "\"identity\":{\"tenantId\":1,", "\"identity\":{\"tenantId\":1,\"tenantId\":1,"),
        "payload is not valid JSON");
    assertPayloadRejected(VECTOR_PAYLOAD + "{}", "payload has trailing content");
    assertPayloadRejected(VECTOR_PAYLOAD.substring(0, 120), "payload is not valid JSON");
    assertPayloadRejected("{\"secret\":\"TOPSECRET-VALUE\"", "payload is not valid JSON");
  }

  @Test
  void rejectsRuleAndColumnCorruption() {
    assertPayloadRejected(
        tamper(VECTOR_PAYLOAD, "\"columns\":[\"action\"]", "\"columns\":[\"action\",\"extra\"]"),
        "rules must match columns one to one");

    List<String> columns = List.of("a", "b");
    List<ExportColumnRule> rules = List.of(clear("a"), clear("b"));
    String twoColumns = canonical(facts("CSV", "text/csv", columns, rules, VECTOR_DOCUMENT));
    assertPayloadRejected(
        tamper(twoColumns, "\"field\":\"b\"", "\"field\":\"a\""),
        "rules must follow the column order");
    assertPayloadRejected(
        tamper(twoColumns, "\"columns\":[\"a\",\"b\"]", "\"columns\":[\"a\",\"a\"]"),
        "columns must not repeat");

    String maskedPayload =
        canonical(
            facts(
                "CSV",
                "text/csv",
                List.of("phone"),
                List.of(masked("phone", "PHONE")),
                VECTOR_DOCUMENT));
    assertPayloadRejected(
        tamper(maskedPayload, "\"PHONE\"", "\"SSN\""), "canonical mask pattern");
    assertPayloadRejected(
        tamper(maskedPayload, "\"pattern\":\"PHONE\"", "\"pattern\":null"),
        "has an invalid masked rule");

    assertPayloadRejected(
        tamper(VECTOR_PAYLOAD, "\"planSha256\":\"" + PLAN_SHA, "\"planSha256\":\"" + "b".repeat(64)),
        "planSha256 does not match the rules");
  }

  @Test
  void rejectsScopeRelationCorruption() {
    assertPayloadRejected(
        tamper(VECTOR_PAYLOAD, "\"environmentId\":null", "\"environmentId\":4"),
        "environmentId requires environmentGameId");
    String conflicting =
        tamper(
            tamper(
                tamper(VECTOR_PAYLOAD, "\"gameId\":null", "\"gameId\":9"),
                "\"environmentId\":null",
                "\"environmentId\":4"),
            "\"environmentGameId\":null",
            "\"environmentGameId\":8");
    assertPayloadRejected(conflicting, "environmentGameId conflicts with gameId");
  }

  @Test
  void rejectsContentMismatchAndBadLength() {
    assertPayloadRejected(
        tamper(VECTOR_PAYLOAD, "\"contentType\":\"text/csv\"", "\"contentType\":\"application/json\""),
        "contentType does not match format");
    assertPayloadRejected(
        tamper(VECTOR_PAYLOAD, "\"length\":18", "\"length\":-1"), "contentLength is out of range");
    assertPayloadRejected(
        tamper(VECTOR_PAYLOAD, CONTENT_SHA, CONTENT_SHA.toUpperCase(Locale.ROOT)),
        "contentSha256 must be 64 lowercase hex");
  }

  @Test
  void rejectsOverDeepPayloadBeforeBuildingFacts() {
    String nested = "\"a\":" + "[".repeat(LegacyExportJson.MAX_DEPTH + 4) + "1" + "]".repeat(LegacyExportJson.MAX_DEPTH + 4);
    assertPayloadRejected(
        tamper(VECTOR_PAYLOAD, "\"request\":{\"a\":true,\"z\":1}", "\"request\":{" + nested + "}"),
        "payload exceeds the JSON depth limit");
  }

  @Test
  void errorMessagesDoNotLeakPayloadContent() {
    LegacyExportArtifactFacts secret = withRequest(Map.of("secret", "TOPSECRET-VALUE"));
    LegacyExportArtifactPayload payload = LegacyExportArtifactFactsCodec.encode(secret);
    String text = new String(payload.copyPayload(), UTF_8);
    byte[] tampered = tamper(text, "TOPSECRET-VALUE", "TOPSECRET-VALUF").getBytes(UTF_8);
    assertThatThrownBy(() -> LegacyExportArtifactFactsCodec.decode(tampered, payload.sha256()))
        .isInstanceOf(LegacyExportArtifactFactsException.class)
        .hasMessage("payloadSha256 does not match the payload");

    assertThatThrownBy(
            () ->
                LegacyExportArtifactFactsCodec.decode(
                    "{\"secret\":\"TOPSECRET-VALUE\"".getBytes(UTF_8), sha256Hex("{\"secret\":\"TOPSECRET-VALUE\"".getBytes(UTF_8))))
        .isInstanceOf(LegacyExportArtifactFactsException.class)
        .hasMessage("payload is not valid JSON");
  }

  @Test
  void roundTripsTreesAtThePerTreeBoundaries() {
    LegacyExportArtifactFacts facts =
        withTrees(
            treeAtDepth(LegacyExportJson.MAX_DEPTH),
            treeWithNodes(LegacyExportJson.MAX_NODES));
    LegacyExportArtifactPayload payload = LegacyExportArtifactFactsCodec.encode(facts);
    LegacyExportArtifactFacts decoded = LegacyExportArtifactFactsCodec.decode(payload);
    assertThat(decoded).isEqualTo(facts);
    assertThat(LegacyExportArtifactFactsCodec.encode(decoded).copyPayload())
        .isEqualTo(payload.copyPayload());
  }

  @Test
  void roundTripsTwoTreesAboveTheOldCombinedNodeLimit() {
    LegacyExportArtifactFacts facts =
        withTrees(treeWithNodes(6002), treeWithNodes(6002));
    LegacyExportArtifactPayload payload = LegacyExportArtifactFactsCodec.encode(facts);
    assertThat(LegacyExportArtifactFactsCodec.decode(payload)).isEqualTo(facts);
  }

  @Test
  void rejectsAPerTreeNodeOverflowInACanonicalPayload() {
    String payload =
        tamper(
            VECTOR_PAYLOAD,
            "\"request\":{\"a\":true,\"z\":1}",
            "\"request\":" + nodeTree(LegacyExportJson.MAX_NODES + 1));
    assertPayloadRejected(payload, "generationRequest exceeds the JSON node limit");
  }

  @Test
  void acceptsThePayloadDepthEnvelopeAtItsBoundary() {
    String payload =
        tamper(
            VECTOR_PAYLOAD,
            "\"request\":{\"a\":true,\"z\":1}",
            "\"request\":" + depthTree(LegacyExportJson.MAX_DEPTH));
    byte[] bytes = payload.getBytes(UTF_8);
    LegacyExportArtifactFacts decoded =
        LegacyExportArtifactFactsCodec.decode(bytes, sha256Hex(bytes));
    assertThat(decoded.generation().request()).isNotEmpty();
  }

  @Test
  void rejectsThePayloadDepthEnvelopeAboveItsBoundary() {
    String payload =
        tamper(
            VECTOR_PAYLOAD,
            "\"request\":{\"a\":true,\"z\":1}",
            "\"request\":" + depthTree(LegacyExportJson.MAX_DEPTH + 1));
    assertPayloadRejected(payload, "payload exceeds the JSON depth limit");
  }

  @Test
  void rejectsConflictingCapturedParentGamesInACanonicalPayload() {
    LegacyExportArtifactFacts consistent =
        withScope(null, 4L, 5L, 987654321L, 4L, 987654321L);
    String payload = canonical(consistent);
    String conflicting =
        tamper(payload, "\"zoneGameId\":987654321", "\"zoneGameId\":987654322");
    assertPayloadRejected(conflicting, "zoneGameId conflicts with environmentGameId");
    assertThat(roundTrip(consistent)).isEqualTo(consistent);
  }

  @Test
  void rejectsExtremeNumbersInCanonicalPayloads() {
    String payload = canonical(vectorFacts());
    assertPayloadRejected(
        tamper(payload, "\"z\":1", "\"z\":1e2147483647"), "canonical width");
    assertPayloadRejected(
        tamper(payload, "\"z\":1", "\"z\":1e-2147483647"), "canonical width");
    assertPayloadRejected(
        tamper(payload, "\"z\":1", "\"z\":" + "1".repeat(65)), "canonical width");
  }

  @Test
  void roundTripsNumbersAtTheCanonicalWidthBoundary() {
    LegacyExportArtifactFacts wide =
        withRequest(Map.of("n", new java.math.BigDecimal("1E+63")));
    LegacyExportArtifactFacts decoded = roundTrip(wide);
    assertThat(decoded).isEqualTo(wide);
    assertThat(new String(LegacyExportArtifactFactsCodec.encode(decoded).copyPayload(), UTF_8))
        .contains("\"n\":" + "1" + "0".repeat(63));
  }

  @Test
  void roundTripsTheMaximalColumnSchema() {
    List<String> columns = new ArrayList<>(LegacyExportArtifactFacts.MAX_COLUMNS);
    List<ExportColumnRule> rules = new ArrayList<>(LegacyExportArtifactFacts.MAX_COLUMNS);
    for (int index = 0; index < LegacyExportArtifactFacts.MAX_COLUMNS; index++) {
      String field =
          String.format(Locale.ROOT, "%03d", index)
              + "x".repeat(LegacyExportArtifactFacts.MAX_COLUMN_NAME - 3);
      columns.add(field);
      rules.add(clear(field));
    }
    LegacyExportArtifactFacts facts =
        facts("CSV", "text/csv", columns, rules, VECTOR_DOCUMENT);
    LegacyExportArtifactPayload payload = LegacyExportArtifactFactsCodec.encode(facts);
    LegacyExportArtifactFacts decoded = LegacyExportArtifactFactsCodec.decode(payload);
    assertThat(decoded).isEqualTo(facts);
    assertThat(LegacyExportArtifactFactsCodec.encode(decoded).copyPayload())
        .isEqualTo(payload.copyPayload());
  }

  private static LegacyExportArtifactFacts withTrees(
      Map<String, Object> request, Map<String, Object> hints) {
    LegacyExportArtifactFacts base = vectorFacts();
    return new LegacyExportArtifactFacts(
        base.schemaVersion(),
        base.identity(),
        base.definition(),
        new LegacyExportArtifactFacts.Generation(
            request, hints, base.generation().generatedAt()),
        base.scope(),
        base.projection(),
        base.content());
  }

  private static LegacyExportArtifactFacts withScope(
      Long gameId,
      Long environmentId,
      Long zoneId,
      Long environmentGameId,
      Long zoneEnvironmentId,
      Long zoneGameId) {
    LegacyExportArtifactFacts base = vectorFacts();
    return new LegacyExportArtifactFacts(
        base.schemaVersion(),
        base.identity(),
        base.definition(),
        base.generation(),
        new LegacyExportArtifactFacts.ArtifactScope(
            new LegacyArtifactScope(gameId, environmentId, zoneId),
            environmentGameId,
            zoneEnvironmentId,
            zoneGameId),
        base.projection(),
        base.content());
  }

  /** Builds an object tree whose deepest value sits at {@code deepestDepth} (root = 1). */
  private static Map<String, Object> treeAtDepth(int deepestDepth) {
    Map<String, Object> root = new LinkedHashMap<>();
    Map<String, Object> current = root;
    for (int depth = 1; depth < deepestDepth - 1; depth++) {
      Map<String, Object> next = new LinkedHashMap<>();
      current.put("n", next);
      current = next;
    }
    current.put("z", 1);
    return root;
  }

  /** Builds a request tree with exactly {@code nodes} JSON values (object + array + nulls). */
  private static Map<String, Object> treeWithNodes(int nodes) {
    return Map.of("items", java.util.Collections.nCopies(nodes - 2, null));
  }

  private static String depthTree(int deepestDepth) {
    StringBuilder out = new StringBuilder();
    for (int depth = 1; depth < deepestDepth - 1; depth++) out.append("{\"n\":");
    out.append("{\"z\":1}");
    for (int depth = 1; depth < deepestDepth - 1; depth++) out.append('}');
    return out.toString();
  }

  private static String nodeTree(int nodes) {
    StringBuilder out = new StringBuilder("{\"items\":[");
    for (int index = 0; index < nodes - 2; index++) {
      if (index > 0) out.append(',');
      out.append("null");
    }
    return out.append("]}").toString();
  }

  private static LegacyExportArtifactFacts vectorFacts() {
    return new LegacyExportArtifactFacts(
        1,
        new LegacyExportArtifactFacts.Identity(
            1L, 7L, "audit-logs", "CSV", "exports/1/7-x.csv", "tenant-1-export-7"),
        new LegacyExportArtifactFacts.Definition(
            3L, 1L, 0L, "audit-logs", QuerySourceKind.JPA, "audit-logs", SPEC_SHA),
        new LegacyExportArtifactFacts.Generation(
            Map.of("z", 1, "a", true), Map.of("page", 1, "pageSize", 50), GENERATED_AT),
        new LegacyExportArtifactFacts.ArtifactScope(
            new LegacyArtifactScope(null, null, null), null, null, null),
        new LegacyExportArtifactFacts.Projection(
            List.of("action"), 1, List.of(clear("action")), PLAN_SHA),
        new LegacyExportArtifactFacts.Content(CONTENT_SHA, VECTOR_DOCUMENT.length, "text/csv"));
  }

  private static LegacyExportArtifactFacts facts(
      String format,
      String contentType,
      List<String> columns,
      List<ExportColumnRule> rules,
      byte[] document) {
    return new LegacyExportArtifactFacts(
        1,
        new LegacyExportArtifactFacts.Identity(
            1L,
            7L,
            "audit-logs",
            format,
            "exports/1/7-x." + format.toLowerCase(Locale.ROOT),
            "tenant-1-export-7"),
        new LegacyExportArtifactFacts.Definition(
            3L, 1L, 0L, "audit-logs", QuerySourceKind.JPA, "audit-logs", SPEC_SHA),
        new LegacyExportArtifactFacts.Generation(
            Map.of("source", "audit-logs"), Map.of("page", 1), GENERATED_AT),
        new LegacyExportArtifactFacts.ArtifactScope(
            new LegacyArtifactScope(null, null, null), null, null, null),
        new LegacyExportArtifactFacts.Projection(
            columns, 1, rules, ExportProjectionPlan.of(1, rules).planSha256()),
        new LegacyExportArtifactFacts.Content(sha256Hex(document), document.length, contentType));
  }

  private static LegacyExportArtifactFacts withRequest(Map<String, Object> request) {
    LegacyExportArtifactFacts base = vectorFacts();
    return new LegacyExportArtifactFacts(
        base.schemaVersion(),
        base.identity(),
        base.definition(),
        new LegacyExportArtifactFacts.Generation(
            request, base.generation().hints(), base.generation().generatedAt()),
        base.scope(),
        base.projection(),
        base.content());
  }

  private static LegacyExportArtifactFacts withIdentityTenant(
      LegacyExportArtifactFacts base, long tenantId) {
    return new LegacyExportArtifactFacts(
        base.schemaVersion(),
        new LegacyExportArtifactFacts.Identity(
            tenantId,
            base.identity().exportJobId(),
            base.identity().queryKey(),
            base.identity().format(),
            base.identity().objectKey(),
            base.identity().watermark()),
        base.definition(),
        base.generation(),
        base.scope(),
        base.projection(),
        base.content());
  }

  private static LegacyExportArtifactFacts withDefinition(
      LegacyExportArtifactFacts base, QuerySourceKind kind, long tenantId, long version) {
    return new LegacyExportArtifactFacts(
        base.schemaVersion(),
        base.identity(),
        new LegacyExportArtifactFacts.Definition(
            base.definition().id(),
            tenantId,
            version,
            base.definition().queryKey(),
            kind,
            base.definition().sourceRef(),
            base.definition().specSha256()),
        base.generation(),
        base.scope(),
        base.projection(),
        base.content());
  }

  private static LegacyExportArtifactFacts roundTrip(LegacyExportArtifactFacts facts) {
    LegacyExportArtifactPayload payload = LegacyExportArtifactFactsCodec.encode(facts);
    return LegacyExportArtifactFactsCodec.decode(payload.copyPayload(), payload.sha256());
  }

  private static ExportColumnRule clear(String field) {
    return new ExportColumnRule(field, ExportColumnRule.CLEAR, null, ExportColumnRule.PRESENT);
  }

  private static ExportColumnRule masked(String field, String pattern) {
    return new ExportColumnRule(field, ExportColumnRule.MASKED, pattern, ExportColumnRule.PRESENT);
  }

  private static String canonical(LegacyExportArtifactFacts facts) {
    return new String(LegacyExportArtifactFactsCodec.encode(facts).copyPayload(), UTF_8);
  }

  private static void assertPayloadRejected(String payload, String message) {
    byte[] bytes = payload.getBytes(UTF_8);
    assertThatThrownBy(() -> LegacyExportArtifactFactsCodec.decode(bytes, sha256Hex(bytes)))
        .isInstanceOf(LegacyExportArtifactFactsException.class)
        .hasMessageContaining(message);
  }

  private static String tamper(String text, String target, String replacement) {
    int index = text.indexOf(target);
    assertThat(index).as("tamper target %s", target).isGreaterThanOrEqualTo(0);
    return text.substring(0, index) + replacement + text.substring(index + target.length());
  }

  private static String sha256Hex(byte[] bytes) {
    try {
      return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    } catch (java.security.NoSuchAlgorithmException e) {
      throw new IllegalStateException(e);
    }
  }
}
