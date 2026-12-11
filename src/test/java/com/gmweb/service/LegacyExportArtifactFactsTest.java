package com.gmweb.service;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

/**
 * Schema-v1 value rules for legacy export artifact facts.
 *
 * <p>These are pure value tests: no Spring context, no repository and no clock. Each rejection is
 * checked for the controlled exception type and its stable reason, not merely for "some exception".
 */
class LegacyExportArtifactFactsTest {
  private static final String SPEC_SHA =
      "0f1e2d3c4b5a69788796a5b4c3d2e1f00f1e2d3c4b5a69788796a5b4c3d2e1f0";
  private static final String CONTENT_SHA =
      "fcff756f30f91ad315c254426eee94f177c609ef3d1a7388897482625908ea6b";
  private static final Instant GENERATED_AT = Instant.parse("2026-10-28T03:22:00.123456789Z");

  @Test
  void acceptsUnqualifiedAndCompleteScopes() {
    LegacyExportArtifactFacts unqualified = valid();
    assertThat(unqualified.scope().scope().gameId()).isNull();
    assertThat(unqualified.scope().environmentGameId()).isNull();
    assertThat(unqualified.scope().zoneGameId()).isNull();

    LegacyExportArtifactFacts complete =
        facts(
            List.of("action"),
            List.of(clear("action")),
            new LegacyArtifactScope(9L, 4L, 5L),
            9L,
            4L,
            9L);
    assertThat(complete.scope().scope()).isEqualTo(new LegacyArtifactScope(9L, 4L, 5L));
    assertThat(complete.scope().environmentGameId()).isEqualTo(9L);
    assertThat(complete.scope().zoneEnvironmentId()).isEqualTo(4L);
    assertThat(complete.scope().zoneGameId()).isEqualTo(9L);
  }

  @Test
  void acceptsEnvironmentWithoutGameAndZoneWithoutEnvironment() {
    LegacyExportArtifactFacts environmentOnly =
        facts(List.of("action"), List.of(clear("action")), new LegacyArtifactScope(null, 4L, null), 9L, null, null);
    assertThat(environmentOnly.scope().scope().gameId()).isNull();
    assertThat(environmentOnly.scope().environmentGameId()).isEqualTo(9L);

    LegacyExportArtifactFacts zoneOnly =
        facts(List.of("action"), List.of(clear("action")), new LegacyArtifactScope(null, null, 5L), null, 4L, 9L);
    assertThat(zoneOnly.scope().scope().environmentId()).isNull();
    assertThat(zoneOnly.scope().zoneEnvironmentId()).isEqualTo(4L);
    assertThat(zoneOnly.scope().zoneGameId()).isEqualTo(9L);
  }

  @Test
  void rejectsMissingOrConflictingParentRelations() {
    assertScopeRejected(new LegacyArtifactScope(null, 4L, null), null, null, null, "requires environmentGameId");
    assertScopeRejected(new LegacyArtifactScope(null, null, null), 9L, null, null, "requires environmentId");
    assertScopeRejected(new LegacyArtifactScope(null, null, 5L), null, null, 9L, "requires zoneEnvironmentId");
    assertScopeRejected(new LegacyArtifactScope(null, null, 5L), null, 4L, null, "requires zoneEnvironmentId");
    assertScopeRejected(new LegacyArtifactScope(null, null, null), null, 4L, null, "zone relations require zoneId");
    assertScopeRejected(new LegacyArtifactScope(null, null, null), null, null, 9L, "zone relations require zoneId");
    assertScopeRejected(new LegacyArtifactScope(null, 4L, 5L), 9L, 8L, 9L, "zoneEnvironmentId conflicts");
    assertScopeRejected(new LegacyArtifactScope(9L, 4L, null), 8L, null, null, "environmentGameId conflicts");
    assertScopeRejected(new LegacyArtifactScope(9L, null, 5L), null, 4L, 8L, "zoneGameId conflicts");
    assertScopeRejected(new LegacyArtifactScope(0L, null, null), null, null, null, "gameId must be positive");
    assertScopeRejected(new LegacyArtifactScope(null, -1L, null), null, null, null, "environmentId must be positive");
  }

  @Test
  void rejectsDuplicateOrMisalignedColumns() {
    assertRejected(
        List.of("a", "a"),
        List.of(clear("a"), clear("a")),
        "columns must not repeat");
    assertRejected(
        List.of("a", "b"),
        List.of(clear("a"), clear("a")),
        "rules must follow the column order");
    assertRejected(List.of("a"), List.of(), "rules must match columns one to one");
    assertRejected(List.of(), List.of(), "columns must not be empty");
    assertRejected(List.of(" "), List.of(clear(" ")), "columns must not be blank");
    assertRejected(List.of("x".repeat(121)), List.of(clear("x".repeat(121))), "column name is too long");

    List<String> manyColumns = new ArrayList<>();
    List<ExportColumnRule> manyRules = new ArrayList<>();
    for (int index = 0; index <= LegacyExportArtifactFacts.MAX_COLUMNS; index++) {
      manyColumns.add("c" + index);
      manyRules.add(clear("c" + index));
    }
    assertRejected(manyColumns, manyRules, "columns exceed the column limit");
  }

  @Test
  void rejectsNonCanonicalMaskPatternAndInconsistentRules() {
    assertRejected(List.of("phone"), List.of(masked("phone", "SSN")), "canonical mask pattern");
    assertThatThrownBy(
            () -> new ExportColumnRule("phone", ExportColumnRule.MASKED, null, ExportColumnRule.PRESENT))
        .isInstanceOf(NullPointerException.class)
        .hasMessageContaining("A masked rule requires a pattern");
    assertThatThrownBy(
            () -> new ExportColumnRule("phone", ExportColumnRule.MASKED, "PHONE", ExportColumnRule.ABSENT))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(
            () -> new ExportColumnRule("phone", ExportColumnRule.CLEAR, "PHONE", ExportColumnRule.PRESENT))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void rejectsPlanDigestMismatchAndFuturePlanVersion() {
    List<ExportColumnRule> rules = List.of(clear("action"));
    assertThatThrownBy(
            () ->
                new LegacyExportArtifactFacts.Projection(
                    List.of("action"), 1, rules, "b".repeat(64)))
        .isInstanceOf(LegacyExportArtifactFactsException.class)
        .hasMessageContaining("planSha256 does not match the rules");
    assertThatThrownBy(
            () ->
                new LegacyExportArtifactFacts.Projection(
                    List.of("action"), 2, rules, ExportProjectionPlan.of(2, rules).planSha256()))
        .isInstanceOf(LegacyExportArtifactFactsException.class)
        .hasMessageContaining("planVersion must be the current version");
    assertThatThrownBy(
            () -> new LegacyExportArtifactFacts.Projection(List.of("action"), 1, rules, "A".repeat(64)))
        .isInstanceOf(LegacyExportArtifactFactsException.class)
        .hasMessageContaining("64 lowercase hex");
  }

  @Test
  void rejectsIdentityAndDefinitionBounds() {
    assertThatThrownBy(() -> new LegacyExportArtifactFacts.Identity(0L, 7L, "q", "CSV", "k", "w"))
        .hasMessageContaining("tenantId must be positive");
    assertThatThrownBy(() -> new LegacyExportArtifactFacts.Identity(1L, 0L, "q", "CSV", "k", "w"))
        .hasMessageContaining("exportJobId must be positive");
    assertThatThrownBy(() -> new LegacyExportArtifactFacts.Identity(1L, 7L, " ", "CSV", "k", "w"))
        .hasMessageContaining("queryKey is required");
    assertThatThrownBy(() -> new LegacyExportArtifactFacts.Identity(1L, 7L, "q".repeat(161), "CSV", "k", "w"))
        .hasMessageContaining("queryKey is too long");
    assertThatThrownBy(() -> new LegacyExportArtifactFacts.Identity(1L, 7L, "q", "XML", "k", "w"))
        .hasMessageContaining("format must be CSV or JSON");
    assertThatThrownBy(() -> new LegacyExportArtifactFacts.Identity(1L, 7L, "q", "csv", "k", "w"))
        .hasMessageContaining("format must be CSV or JSON");
    assertThatThrownBy(() -> new LegacyExportArtifactFacts.Identity(1L, 7L, "q", "CSV", " ", "w"))
        .hasMessageContaining("objectKey is required");
    assertThatThrownBy(() -> new LegacyExportArtifactFacts.Identity(1L, 7L, "q", "CSV", "k".repeat(501), "w"))
        .hasMessageContaining("objectKey is too long");
    assertThatThrownBy(() -> new LegacyExportArtifactFacts.Identity(1L, 7L, "q", "CSV", "k", "w".repeat(161)))
        .hasMessageContaining("watermark is too long");

    assertThatThrownBy(() -> new LegacyExportArtifactFacts.Definition(0L, 1L, 0L, "q", QuerySourceKind.JPA, "r", SPEC_SHA))
        .hasMessageContaining("resolvedDefinitionId must be positive");
    assertThatThrownBy(() -> new LegacyExportArtifactFacts.Definition(3L, 0L, 0L, "q", QuerySourceKind.JPA, "r", SPEC_SHA))
        .hasMessageContaining("resolvedDefinitionTenantId must be positive");
    assertThatThrownBy(() -> new LegacyExportArtifactFacts.Definition(3L, 1L, -1L, "q", QuerySourceKind.JPA, "r", SPEC_SHA))
        .hasMessageContaining("definitionVersion must not be negative");
    assertThatThrownBy(() -> new LegacyExportArtifactFacts.Definition(3L, 1L, 0L, "q", null, "r", SPEC_SHA))
        .hasMessageContaining("sourceKind is required");
    assertThatThrownBy(() -> new LegacyExportArtifactFacts.Definition(3L, 1L, 0L, "q", QuerySourceKind.JPA, null, SPEC_SHA))
        .hasMessageContaining("sourceRef is required");
    assertThatThrownBy(() -> new LegacyExportArtifactFacts.Definition(3L, 1L, 0L, "q", QuerySourceKind.JPA, "r".repeat(201), SPEC_SHA))
        .hasMessageContaining("sourceRef is too long");
    assertThatThrownBy(() -> new LegacyExportArtifactFacts.Definition(3L, 1L, 0L, "q", QuerySourceKind.JPA, "r", "A".repeat(64)))
        .hasMessageContaining("specSha256 must be 64 lowercase hex");

    LegacyExportArtifactFacts emptyRef =
        new LegacyExportArtifactFacts(
            1,
            new LegacyExportArtifactFacts.Identity(1L, 7L, "audit-logs", "CSV", "exports/1/7.csv", "tenant-1-export-7"),
            new LegacyExportArtifactFacts.Definition(3L, 1L, 0L, "audit-logs", QuerySourceKind.JPA, "", SPEC_SHA),
            new LegacyExportArtifactFacts.Generation(Map.of(), Map.of(), GENERATED_AT),
            new LegacyExportArtifactFacts.ArtifactScope(new LegacyArtifactScope(null, null, null), null, null, null),
            new LegacyExportArtifactFacts.Projection(
                List.of("action"), 1, List.of(clear("action")), ExportProjectionPlan.of(1, List.of(clear("action"))).planSha256()),
            new LegacyExportArtifactFacts.Content(CONTENT_SHA, 18L, "text/csv"));
    assertThat(emptyRef.definition().sourceRef()).isEmpty();
  }

  @Test
  void rejectsCrossFieldMismatchAndBadContent() {
    List<ExportColumnRule> rules = List.of(clear("action"));
    String planSha = ExportProjectionPlan.of(1, rules).planSha256();
    assertThatThrownBy(
            () ->
                new LegacyExportArtifactFacts(
                    1,
                    new LegacyExportArtifactFacts.Identity(1L, 7L, "audit-logs", "CSV", "exports/1/7.csv", "tenant-1-export-7"),
                    new LegacyExportArtifactFacts.Definition(3L, 1L, 0L, "other-key", QuerySourceKind.JPA, "audit-logs", SPEC_SHA),
                    new LegacyExportArtifactFacts.Generation(Map.of(), Map.of(), GENERATED_AT),
                    new LegacyExportArtifactFacts.ArtifactScope(new LegacyArtifactScope(null, null, null), null, null, null),
                    new LegacyExportArtifactFacts.Projection(List.of("action"), 1, rules, planSha),
                    new LegacyExportArtifactFacts.Content(CONTENT_SHA, 18L, "text/csv")))
        .isInstanceOf(LegacyExportArtifactFactsException.class)
        .hasMessageContaining("queryKey and resolvedDefinitionQueryKey must match");

    assertThatThrownBy(() -> factsWithContent("CSV", "application/json"))
        .isInstanceOf(LegacyExportArtifactFactsException.class)
        .hasMessageContaining("contentType does not match format");
    assertThatThrownBy(() -> new LegacyExportArtifactFacts.Content("A".repeat(64), 18L, "text/csv"))
        .hasMessageContaining("contentSha256 must be 64 lowercase hex");
    assertThatThrownBy(() -> new LegacyExportArtifactFacts.Content(CONTENT_SHA, -1L, "text/csv"))
        .hasMessageContaining("contentLength is out of range");
    assertThatThrownBy(() -> new LegacyExportArtifactFacts.Content(CONTENT_SHA, Integer.MAX_VALUE + 1L, "text/csv"))
        .hasMessageContaining("contentLength is out of range");
    assertThatThrownBy(() -> new LegacyExportArtifactFacts.Content(CONTENT_SHA, 18L, "text/csv-with-a-long-name"))
        .hasMessageContaining("contentType is required");
  }

  @Test
  void rejectsOutOfRangeGeneratedAt() {
    assertThatThrownBy(() -> new LegacyExportArtifactFacts.Generation(Map.of(), Map.of(), null))
        .hasMessageContaining("generatedAt is required");
    assertThatThrownBy(
            () ->
                new LegacyExportArtifactFacts.Generation(
                    Map.of(), Map.of(), Instant.EPOCH.minusSeconds(1)))
        .hasMessageContaining("generatedAt is outside the supported range");
    assertThatThrownBy(
            () ->
                new LegacyExportArtifactFacts.Generation(
                    Map.of(),
                    Map.of(),
                    Instant.parse("9999-12-31T23:59:59Z").plusSeconds(1)))
        .hasMessageContaining("generatedAt is outside the supported range");
  }

  @Test
  void rejectsNonJsonAndOverLimitInputTrees() {
    assertTreeRejected(Map.of("value", new Object()), "not JSON");
    assertTreeRejected(Map.of("value", Double.NaN), "non-finite number");
    assertTreeRejected(Map.of("value", Double.POSITIVE_INFINITY), "non-finite number");
    assertTreeRejected(Map.of("value", new AtomicInteger(1)), "unsupported number");

    Map<String, Object> cyclic = new LinkedHashMap<>();
    cyclic.put("self", cyclic);
    assertTreeRejected(cyclic, "contains a cycle");

    Map<Object, Object> nonStringKey = new LinkedHashMap<>();
    nonStringKey.put(1, "x");
    assertTreeRejected(rawMap(nonStringKey), "non-string key");

    assertTreeRejected(Map.of("value", "\uD800"), "unpaired surrogate");
    assertTreeRejected(Map.of("value", "x".repeat(LegacyExportJson.MAX_TEXT + 1)), "text limit");
    assertTreeRejected(nestedTree(LegacyExportJson.MAX_DEPTH), "depth limit");
    assertTreeRejected(Map.of("value", nullList(LegacyExportJson.MAX_NODES)), "node limit");

    Map<String, Object> shared = Map.of("k", 1);
    LegacyExportArtifactFacts accepted = factsWithRequest(Map.of("a", shared, "b", shared));
    assertThat(accepted.generation().request()).containsKeys("a", "b");

    LegacyExportArtifactFacts boundary =
        factsWithRequest(nestedTree(LegacyExportJson.MAX_DEPTH - 2));
    assertThat(boundary.generation().request()).isNotEmpty();
  }

  @Test
  @SuppressWarnings("unchecked")
  void freezesInputTreesAndListsAgainstLaterMutation() {
    List<Object> nested = new ArrayList<>(List.of("kept"));
    Map<String, Object> request = new LinkedHashMap<>();
    request.put("fields", nested);
    LegacyExportArtifactFacts facts = factsWithRequest(request);

    nested.add("changed");
    request.put("extra", "changed");
    assertThat(facts.generation().request()).containsOnlyKeys("fields");
    assertThat((List<Object>) facts.generation().request().get("fields")).containsExactly("kept");
    assertThatThrownBy(() -> facts.generation().request().put("x", 1))
        .isInstanceOf(UnsupportedOperationException.class);
    assertThatThrownBy(
            () -> ((List<Object>) facts.generation().request().get("fields")).add("x"))
        .isInstanceOf(UnsupportedOperationException.class);

    List<String> columns = new ArrayList<>(List.of("action"));
    List<ExportColumnRule> rules = new ArrayList<>(List.of(clear("action")));
    LegacyExportArtifactFacts captured =
        facts(columns, rules, new LegacyArtifactScope(null, null, null), null, null, null);
    columns.add("other");
    rules.clear();
    assertThat(captured.projection().columns()).containsExactly("action");
    assertThat(captured.projection().rules()).hasSize(1);
    assertThat(captured.plan().planSha256()).isEqualTo(captured.projection().planSha256());
  }

  @Test
  void redactsSensitiveTreesFromToString() {
    LegacyExportArtifactFacts facts = factsWithRequest(Map.of("secret", "TOPSECRET-VALUE"));
    assertThat(facts.toString())
        .contains("exportJobId=7")
        .doesNotContain("TOPSECRET-VALUE")
        .doesNotContain("audit-logs");
  }

  @Test
  void rejectsConflictingCapturedParentGamesWhenExplicitGameIsNull() {
    assertScopeRejected(
        new LegacyArtifactScope(null, 4L, 5L),
        9L,
        4L,
        10L,
        "zoneGameId conflicts with environmentGameId");
  }

  @Test
  void acceptsConsistentCapturedParentGamesWhenExplicitGameIsNull() {
    LegacyExportArtifactFacts facts =
        facts(
            List.of("action"),
            List.of(clear("action")),
            new LegacyArtifactScope(null, 4L, 5L),
            9L,
            4L,
            9L);
    assertThat(facts.scope().scope().gameId()).isNull();
    assertThat(facts.scope().environmentGameId()).isEqualTo(9L);
    assertThat(facts.scope().zoneEnvironmentId()).isEqualTo(4L);
    assertThat(facts.scope().zoneGameId()).isEqualTo(9L);
  }

  @Test
  void roundTripsTreesAtThePerTreeBoundaries() {
    LegacyExportArtifactFacts facts =
        factsWithTrees(
            treeAtDepth(LegacyExportJson.MAX_DEPTH),
            treeWithNodes(LegacyExportJson.MAX_NODES));
    LegacyExportArtifactPayload payload = LegacyExportArtifactFactsCodec.encode(facts);
    LegacyExportArtifactFacts decoded = LegacyExportArtifactFactsCodec.decode(payload);
    assertThat(decoded).isEqualTo(facts);
    assertThat(LegacyExportArtifactFactsCodec.encode(decoded).copyPayload())
        .isEqualTo(payload.copyPayload());
  }

  @Test
  void roundTripsTwoTreesAtTheNodeLimit() {
    LegacyExportArtifactFacts facts =
        factsWithTrees(
            treeWithNodes(LegacyExportJson.MAX_NODES),
            treeWithNodes(LegacyExportJson.MAX_NODES));
    LegacyExportArtifactPayload payload = LegacyExportArtifactFactsCodec.encode(facts);
    assertThat(LegacyExportArtifactFactsCodec.decode(payload)).isEqualTo(facts);
  }

  @Test
  void rejectsTreesAboveThePerTreeLimits() {
    assertThatThrownBy(
            () ->
                factsWithTrees(
                    treeAtDepth(LegacyExportJson.MAX_DEPTH + 1), Map.of()))
        .isInstanceOf(LegacyExportArtifactFactsException.class)
        .hasMessageContaining("generationRequest exceeds the JSON depth limit");
    assertThatThrownBy(
            () ->
                factsWithTrees(
                    Map.of(), treeAtDepth(LegacyExportJson.MAX_DEPTH + 1)))
        .isInstanceOf(LegacyExportArtifactFactsException.class)
        .hasMessageContaining("executionHints exceeds the JSON depth limit");
    assertThatThrownBy(
            () ->
                factsWithTrees(
                    treeWithNodes(LegacyExportJson.MAX_NODES + 1), Map.of()))
        .isInstanceOf(LegacyExportArtifactFactsException.class)
        .hasMessageContaining("generationRequest exceeds the JSON node limit");
    assertThatThrownBy(
            () ->
                factsWithTrees(
                    Map.of(), treeWithNodes(LegacyExportJson.MAX_NODES + 1)))
        .isInstanceOf(LegacyExportArtifactFactsException.class)
        .hasMessageContaining("executionHints exceeds the JSON node limit");
  }

  @Test
  void rejectsNumbersWhoseCanonicalTextExceedsTheWidthBeforeNormalization() {
    assertNumberRejected(new BigDecimal("1E+2147483647"));
    assertNumberRejected(new BigDecimal("1E-2147483647"));
    assertNumberRejected(new BigDecimal(BigInteger.TEN, Integer.MIN_VALUE));
    assertNumberRejected(new BigDecimal("1E+64"));
    assertNumberRejected(new BigDecimal("-1E+63"));
    assertNumberRejected(new BigDecimal("1E-63"));
  }

  @Test
  void acceptsCanonicalNumbersAtTheWidthBoundary() {
    LegacyExportArtifactFacts wide = factsWithRequest(Map.of("n", new BigDecimal("1E+63")));
    assertThat(new String(LegacyExportArtifactFactsCodec.encode(wide).copyPayload(), UTF_8))
        .contains("\"n\":" + "1" + "0".repeat(63));
    assertThat(LegacyExportArtifactFactsCodec.decode(LegacyExportArtifactFactsCodec.encode(wide)))
        .isEqualTo(wide);

    LegacyExportArtifactFacts tiny = factsWithRequest(Map.of("n", new BigDecimal("1E-62")));
    assertThat(new String(LegacyExportArtifactFactsCodec.encode(tiny).copyPayload(), UTF_8))
        .contains("\"n\":0." + "0".repeat(61) + "1");
    assertThat(LegacyExportArtifactFactsCodec.decode(LegacyExportArtifactFactsCodec.encode(tiny)))
        .isEqualTo(tiny);

    for (String zero : List.of("0", "0.0", "0E+2147483647", "-0.0")) {
      LegacyExportArtifactFacts facts = factsWithRequest(Map.of("n", new BigDecimal(zero)));
      assertThat(new String(LegacyExportArtifactFactsCodec.encode(facts).copyPayload(), UTF_8))
          .contains("\"n\":0}");
    }

    LegacyExportArtifactPayload one =
        LegacyExportArtifactFactsCodec.encode(factsWithRequest(Map.of("n", 1)));
    LegacyExportArtifactPayload oneDotZero =
        LegacyExportArtifactFactsCodec.encode(factsWithRequest(Map.of("n", 1.0d)));
    LegacyExportArtifactPayload oneDotZeroZero =
        LegacyExportArtifactFactsCodec.encode(factsWithRequest(Map.of("n", new BigDecimal("1.00"))));
    assertThat(oneDotZero.sha256()).isEqualTo(one.sha256());
    assertThat(oneDotZeroZero.sha256()).isEqualTo(one.sha256());
    assertThat(
            new String(
                LegacyExportArtifactFactsCodec.encode(
                        factsWithRequest(Map.of("n", new BigDecimal("0.001"))))
                    .copyPayload(),
                UTF_8))
        .contains("\"n\":0.001}");
  }

  private static void assertNumberRejected(BigDecimal value) {
    assertThatThrownBy(
            () ->
                new LegacyExportArtifactFacts.Generation(
                    Map.of("n", value), Map.of(), GENERATED_AT))
        .isInstanceOf(LegacyExportArtifactFactsException.class)
        .hasMessageContaining("canonical width");
  }

  private static LegacyExportArtifactFacts factsWithTrees(
      Map<String, Object> request, Map<String, Object> hints) {
    return new LegacyExportArtifactFacts(
        1,
        new LegacyExportArtifactFacts.Identity(
            1L, 7L, "audit-logs", "CSV", "exports/1/7-x.csv", "tenant-1-export-7"),
        new LegacyExportArtifactFacts.Definition(
            3L, 1L, 0L, "audit-logs", QuerySourceKind.JPA, "audit-logs", SPEC_SHA),
        new LegacyExportArtifactFacts.Generation(request, hints, GENERATED_AT),
        new LegacyExportArtifactFacts.ArtifactScope(
            new LegacyArtifactScope(null, null, null), null, null, null),
        new LegacyExportArtifactFacts.Projection(
            List.of("action"),
            1,
            List.of(clear("action")),
            ExportProjectionPlan.of(1, List.of(clear("action"))).planSha256()),
        new LegacyExportArtifactFacts.Content(CONTENT_SHA, 18L, "text/csv"));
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

  private static LegacyExportArtifactFacts valid() {
    return facts(List.of("action"), List.of(clear("action")), new LegacyArtifactScope(null, null, null), null, null, null);
  }

  private static LegacyExportArtifactFacts factsWithContent(String format, String contentType) {
    List<ExportColumnRule> rules = List.of(clear("action"));
    return new LegacyExportArtifactFacts(
        1,
        new LegacyExportArtifactFacts.Identity(1L, 7L, "audit-logs", format, "exports/1/7.csv", "tenant-1-export-7"),
        new LegacyExportArtifactFacts.Definition(3L, 1L, 0L, "audit-logs", QuerySourceKind.JPA, "audit-logs", SPEC_SHA),
        new LegacyExportArtifactFacts.Generation(Map.of(), Map.of(), GENERATED_AT),
        new LegacyExportArtifactFacts.ArtifactScope(new LegacyArtifactScope(null, null, null), null, null, null),
        new LegacyExportArtifactFacts.Projection(
            List.of("action"), 1, rules, ExportProjectionPlan.of(1, rules).planSha256()),
        new LegacyExportArtifactFacts.Content(CONTENT_SHA, 18L, contentType));
  }

  private static LegacyExportArtifactFacts factsWithRequest(Map<String, Object> request) {    return facts(
        List.of("action"),
        List.of(clear("action")),
        new LegacyArtifactScope(null, null, null),
        null,
        null,
        null,
        request);
  }

  private static LegacyExportArtifactFacts facts(
      List<String> columns,
      List<ExportColumnRule> rules,
      LegacyArtifactScope scope,
      Long environmentGameId,
      Long zoneEnvironmentId,
      Long zoneGameId) {
    return facts(columns, rules, scope, environmentGameId, zoneEnvironmentId, zoneGameId, Map.of("source", "audit-logs"));
  }

  private static LegacyExportArtifactFacts facts(
      List<String> columns,
      List<ExportColumnRule> rules,
      LegacyArtifactScope scope,
      Long environmentGameId,
      Long zoneEnvironmentId,
      Long zoneGameId,
      Map<String, Object> request) {
    return new LegacyExportArtifactFacts(
        1,
        new LegacyExportArtifactFacts.Identity(1L, 7L, "audit-logs", "CSV", "exports/1/7-x.csv", "tenant-1-export-7"),
        new LegacyExportArtifactFacts.Definition(3L, 1L, 0L, "audit-logs", QuerySourceKind.JPA, "audit-logs", SPEC_SHA),
        new LegacyExportArtifactFacts.Generation(request, Map.of("page", 1), GENERATED_AT),
        new LegacyExportArtifactFacts.ArtifactScope(scope, environmentGameId, zoneEnvironmentId, zoneGameId),
        new LegacyExportArtifactFacts.Projection(
            columns,
            ExportProjectionPlan.CURRENT_VERSION,
            rules,
            ExportProjectionPlan.of(ExportProjectionPlan.CURRENT_VERSION, rules).planSha256()),
        new LegacyExportArtifactFacts.Content(CONTENT_SHA, 18L, "text/csv"));
  }

  private static ExportColumnRule clear(String field) {
    return new ExportColumnRule(field, ExportColumnRule.CLEAR, null, ExportColumnRule.PRESENT);
  }

  private static ExportColumnRule masked(String field, String pattern) {
    return new ExportColumnRule(field, ExportColumnRule.MASKED, pattern, ExportColumnRule.PRESENT);
  }

  private static void assertScopeRejected(
      LegacyArtifactScope scope,
      Long environmentGameId,
      Long zoneEnvironmentId,
      Long zoneGameId,
      String message) {
    assertThatThrownBy(
            () ->
                facts(
                    List.of("action"),
                    List.of(clear("action")),
                    scope,
                    environmentGameId,
                    zoneEnvironmentId,
                    zoneGameId))
        .isInstanceOf(LegacyExportArtifactFactsException.class)
        .hasMessageContaining(message);
  }

  private static void assertRejected(
      List<String> columns, List<ExportColumnRule> rules, String message) {
    assertThatThrownBy(
            () ->
                facts(columns, rules, new LegacyArtifactScope(null, null, null), null, null, null))
        .isInstanceOf(LegacyExportArtifactFactsException.class)
        .hasMessageContaining(message);
  }

  private static void assertTreeRejected(Map<String, Object> request, String message) {
    assertThatThrownBy(() -> factsWithRequest(request))
        .isInstanceOf(LegacyExportArtifactFactsException.class)
        .hasMessageContaining(message);
  }

  @SuppressWarnings({"unchecked", "rawtypes"})
  private static Map<String, Object> rawMap(Map<Object, Object> value) {
    return (Map) value;
  }

  private static Map<String, Object> nestedTree(int depth) {
    Map<String, Object> root = new LinkedHashMap<>();
    Map<String, Object> current = root;
    for (int index = 1; index < depth; index++) {
      Map<String, Object> next = new LinkedHashMap<>();
      current.put("n", next);
      current = next;
    }
    current.put("leaf", 1);
    return root;
  }

  private static List<Object> nullList(int size) {
    List<Object> values = new ArrayList<>(size);
    for (int index = 0; index < size; index++) values.add(null);
    return values;
  }
}
