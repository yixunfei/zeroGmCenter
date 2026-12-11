package com.gmweb.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.gmweb.model.ExportJob;
import com.gmweb.model.QueryDefinition;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * Pure gate for the capture factory: it must consume the receipt definition, the applied plan, the
 * encoded bytes and explicit request/hints, freeze them, and never touch a repository or policy.
 */
class LegacyExportArtifactFactoryTest {
  private final LegacyExportArtifactFactory factory = new LegacyExportArtifactFactory();

  @Test
  void capturesTheReceiptDefinitionTheAppliedPlanAndTheEncodedBytes() {
    ResolvedDefinition definition = definition("JPA", "audit-logs");
    ExportProjectionPlan plan =
        plan(rule("action", ExportColumnRule.CLEAR, null, ExportColumnRule.PRESENT));
    byte[] content = "action\r\nkept-1\r\n".getBytes(StandardCharsets.UTF_8);

    LegacyExportArtifactDraft draft =
        factory.capture(
            job(2L, 7L, "audit", "CSV"),
            definition,
            plan,
            List.of("action"),
            Map.of("page", 0),
            Map.of("pageSize", 20),
            scope(null, null, null),
            "exports/2/7-a.csv",
            "tenant-2-export-7",
            content,
            1);

    assertThat(draft.identity().tenantId()).isEqualTo(2L);
    assertThat(draft.identity().exportJobId()).isEqualTo(7L);
    assertThat(draft.definition().id()).isEqualTo(definition.id());
    assertThat(draft.definition().specSha256()).isEqualTo(definition.specSha256());
    assertThat(draft.plan().planSha256()).isEqualTo(plan.planSha256());
    assertThat(draft.columns()).containsExactly("action");
    assertThat(draft.contentSha256()).isEqualTo(ExportProjectionPlan.sha256(content));
    assertThat(draft.contentLength()).isEqualTo(content.length);
    assertThat(draft.contentType()).isEqualTo("text/csv");
    assertThat(draft.rowCount()).isEqualTo(1);

    Instant generatedAt = Instant.parse("2026-10-28T03:22:00.123456Z");
    LegacyExportArtifactPayload payload = LegacyExportArtifactFactsCodec.encode(draft.factsAt(generatedAt));
    LegacyExportArtifactFacts decoded = LegacyExportArtifactFactsCodec.decode(payload);
    assertThat(decoded).isEqualTo(draft.factsAt(generatedAt));
    assertThat(decoded.generation().generatedAt()).isEqualTo(generatedAt);
    assertThat(decoded.content().sha256()).isEqualTo(draft.contentSha256());
    assertThat(decoded.projection().rules()).containsExactlyElementsOf(plan.rules());
  }

  @Test
  void freezesTheRequestAndHintsAgainstLaterMutationOfTheSourceContainers() {
    Map<String, Object> nested = new LinkedHashMap<>();
    nested.put("filter", new ArrayList<>(List.of("a", "b")));
    Map<String, Object> request = new LinkedHashMap<>();
    request.put("parameters", nested);
    Map<String, Object> hints = new LinkedHashMap<>();
    hints.put("columns", new ArrayList<>(List.of("action")));
    byte[] content = "x".getBytes(StandardCharsets.UTF_8);

    LegacyExportArtifactDraft draft =
        factory.capture(
            job(2L, 8L, "audit", "CSV"),
            definition("JPA", "audit-logs"),
            plan(rule("action", ExportColumnRule.CLEAR, null, ExportColumnRule.PRESENT)),
            List.of("action"),
            request,
            hints,
            scope(null, null, null),
            "exports/2/8-a.csv",
            "tenant-2-export-8",
            content,
            0);

    nested.put("filter", new ArrayList<>(List.of("changed")));
    request.put("late", "value");
    hints.put("columns", new ArrayList<>(List.of("other")));
    content[0] = 'y';

    assertThat(draft.generationRequest()).containsOnlyKeys("parameters");
    @SuppressWarnings("unchecked")
    Map<String, Object> capturedNested = (Map<String, Object>) draft.generationRequest().get("parameters");
    assertThat(capturedNested.get("filter")).isEqualTo(List.of("a", "b"));
    assertThat(draft.executionHints().get("columns")).isEqualTo(List.of("action"));
    assertThat(draft.contentSha256())
        .isEqualTo(ExportProjectionPlan.sha256("x".getBytes(StandardCharsets.UTF_8)));
  }

  @Test
  void rejectsColumnsThatDoNotFollowTheAppliedPlan() {
    assertThatThrownBy(
            () ->
                factory.capture(
                    job(2L, 9L, "audit", "CSV"),
                    definition("JPA", "audit-logs"),
                    plan(rule("action", ExportColumnRule.CLEAR, null, ExportColumnRule.PRESENT)),
                    List.of("operator"),
                    Map.of(),
                    Map.of(),
                    scope(null, null, null),
                    "exports/2/9-a.csv",
                    "tenant-2-export-9",
                    "x".getBytes(StandardCharsets.UTF_8),
                    1))
        .isInstanceOf(LegacyExportArtifactFactsException.class)
        .hasMessageContaining("order");
  }

  @Test
  void usesTheContentTypeOfTheJobFormat() {
    ExportJob job = job(2L, 10L, "audit", "JSON");
    LegacyExportArtifactDraft draft =
        factory.capture(
            job,
            definition("JPA", "audit-logs"),
            plan(rule("action", ExportColumnRule.CLEAR, null, ExportColumnRule.PRESENT)),
            List.of("action"),
            Map.of(),
            Map.of(),
            scope(null, null, null),
            "exports/2/10-a.json",
            "tenant-2-export-10",
            "{}".getBytes(StandardCharsets.UTF_8),
            0);
    assertThat(draft.contentType()).isEqualTo("application/json");
  }

  @Test
  void mapsAllThreeSourceKindsAndTheTenantOneFallbackIntoTheFactsValue() {
    for (String kind : List.of("JPA", "SQL_READONLY", "HTTP_JSON")) {
      ResolvedDefinition definition = definition(kind, kind.equals("JPA") ? "audit-logs" : "42");
      LegacyExportArtifactDraft draft =
          factory.capture(
              job(2L, 11L, "audit", "CSV"),
              definition,
              plan(rule("action", ExportColumnRule.CLEAR, null, ExportColumnRule.PRESENT)),
              List.of("action"),
              Map.of(),
              Map.of(),
              scope(null, null, null),
              "exports/2/11-a.csv",
              "tenant-2-export-11",
              "x".getBytes(StandardCharsets.UTF_8),
              0);
      LegacyExportArtifactFacts decoded =
          LegacyExportArtifactFactsCodec.decode(
              LegacyExportArtifactFactsCodec.encode(draft.factsAt(Instant.EPOCH)));
      assertThat(decoded.definition().sourceKind().name()).isEqualTo(kind);
      assertThat(decoded.definition().tenantId()).as("tenant-1 fallback is legal").isEqualTo(1L);
      assertThat(decoded.definition().version()).isZero();
    }
  }

  @Test
  void rejectsACaptureThatWouldExceedTheCanonicalPayloadBudgetBeforeAnyWrite() {
    Map<String, Object> oversized = new LinkedHashMap<>();
    for (int index = 0; index < 40; index++) oversized.put("k" + index, "x".repeat(8_000));

    assertThatThrownBy(
            () ->
                factory.capture(
                    job(2L, 12L, "audit", "CSV"),
                    definition("JPA", "audit-logs"),
                    plan(rule("action", ExportColumnRule.CLEAR, null, ExportColumnRule.PRESENT)),
                    List.of("action"),
                    oversized,
                    Map.of(),
                    scope(null, null, null),
                    "exports/2/12-a.csv",
                    "tenant-2-export-12",
                    "x".getBytes(StandardCharsets.UTF_8),
                    0))
        .isInstanceOf(LegacyExportArtifactFactsException.class)
        .hasMessageContaining("size limit");
  }

  private ExportJob job(long tenant, long id, String key, String format) {
    ExportJob job = new ExportJob();
    job.setId(id);
    job.setTenantId(tenant);
    job.setQueryKey(key);
    job.setFormat(format);
    return job;
  }

  private ResolvedDefinition definition(String sourceKind, String sourceRef) {
    QueryDefinition entity = new QueryDefinition();
    entity.setId(5L);
    entity.setTenantId(1L);
    entity.setVersion(0L);
    entity.setQueryKey("audit");
    entity.setSourceKind(sourceKind);
    entity.setSourceRef(sourceRef);
    entity.setStatus("PUBLISHED");
    entity.setExportAllowed(true);
    entity.setDefinitionJson("{\"fields\":[\"action\"]}");
    return ResolvedDefinition.of(entity);
  }

  private ExportProjectionPlan plan(ExportColumnRule... rules) {
    return ExportProjectionPlan.of(ExportProjectionPlan.CURRENT_VERSION, List.of(rules));
  }

  private ExportColumnRule rule(String field, String effect, String pattern, String state) {
    return new ExportColumnRule(field, effect, pattern, state);
  }

  private LegacyExportArtifactFacts.ArtifactScope scope(Long game, Long environment, Long zone) {
    return new LegacyExportArtifactFacts.ArtifactScope(
        new LegacyArtifactScope(game, environment, zone), null, null, null);
  }
}
