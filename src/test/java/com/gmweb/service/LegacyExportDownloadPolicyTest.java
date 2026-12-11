package com.gmweb.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.gmweb.model.DecryptionGrant;
import com.gmweb.model.ExportJob;
import com.gmweb.model.FieldPolicy;
import com.gmweb.model.LegacyExportArtifactFact;
import com.gmweb.model.QueryDefinition;
import com.gmweb.platform.ObjectStore;
import com.gmweb.repo.DataSourceRepository;
import com.gmweb.repo.DecryptionGrantRepository;
import com.gmweb.repo.ExportJobRepository;
import com.gmweb.repo.FieldPolicyRepository;
import com.gmweb.repo.LegacyExportArtifactFactRepository;
import com.gmweb.repo.QueryDefinitionRepository;
import com.gmweb.security.AuthorizationService;
import com.gmweb.security.TenantContext;
import com.gmweb.service.LegacyExportDownloadFactsService.JobBinding;
import com.gmweb.service.LegacyExportDownloadFactsService.VerifiedFacts;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.boot.test.mock.mockito.SpyBean;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * H2 gate for the legacy download policy review: the current definition, the captured artifact
 * scope, the caller's VIEW/EXPORT permissions and the captured rendering rules are re-checked
 * before any object read, and only the approved B0/A-allow matrix is accepted.
 */
@SpringBootTest(
    properties = {
      "spring.datasource.url=jdbc:h2:mem:legacy-download-policy;MODE=MySQL;DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=10000",
      "spring.datasource.username=sa",
      "spring.datasource.password=",
      "spring.jpa.hibernate.ddl-auto=none",
      "app.data-platform.worker.enabled=false",
      "app.scheduler.enabled=false",
      "app.scheduler.recovery.enabled=false",
      "app.platform.worker.fixed-delay-ms=3600000",
      "spring.task.scheduling.enabled=false"
    })
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class LegacyExportDownloadPolicyTest {
  @Autowired LegacyExportDownloadPolicyService policy;
  @Autowired LegacyExportDownloadFactsService reader;
  @Autowired LegacyExportArtifactCompletionService completion;
  @Autowired LegacyExportArtifactFactory factory;
  @Autowired LegacyExportArtifactFactRepository factRows;
  @Autowired ExportJobRepository jobs;
  @Autowired QueryDefinitionRepository definitions;
  @Autowired FieldPolicyRepository fieldPolicies;
  @Autowired FieldPolicyService fieldPolicyService;
  @Autowired DecryptionGrantRepository grants;
  @Autowired JdbcTemplate jdbc;
  @SpyBean QueryEngineService queries;
  @SpyBean LegacyExportProjection projection;
  @MockBean AuthorizationService authorization;
  @MockBean ObjectStore objectStore;
  @MockBean DailyExportQuota quotas;
  @MockBean MetricsService metrics;
  @MockBean DataSourceRepository dataSources;
  @MockBean DataSourceExecutionService execution;
  @MockBean CommandWorker commandWorker;
  @MockBean UnifiedTaskWorker unifiedTaskWorker;
  @MockBean MailScheduler mailScheduler;
  @MockBean OutboxWorker outboxWorker;

  @BeforeEach
  void clean() {
    reset(queries, projection);
    SecurityContextHolder.clearContext();
    TenantContext.clear();
    TenantContext.set(1L);
    TenantContext.setActor("owner");
    authenticate("owner", 1L);
    jdbc.update("DELETE FROM legacy_export_artifact_facts");
    jdbc.update("DELETE FROM export_jobs");
    jdbc.update("DELETE FROM decryption_grants");
    jdbc.update("DELETE FROM field_policies");
    jdbc.update("DELETE FROM query_definitions");
    jdbc.update("DELETE FROM audit_logs");
    jdbc.update("DELETE FROM tenants WHERE id <> 1");
    jdbc.update("MERGE INTO tenants (id,tenant_key,name,status) KEY(id) VALUES (2,'download-policy','download-policy','ACTIVE')");
    when(authorization.has(any(), anyString())).thenReturn(true);
  }

  @AfterEach
  void clear() {
    reset(queries, projection);
    SecurityContextHolder.clearContext();
    TenantContext.clear();
  }

  @Test
  void realCompletedArtifactPassesAgainstTheCurrentDefinitionAndPolicies() {
    QueryDefinition definition = definition(1L, "policy-ok", "{\"fields\":[\"action\"]}");
    fieldPolicy(1L, "action", true, false, null);
    ExportJob job = running(1L, "policy-ok");
    ExportJob done =
        completion.complete(1L, job.getId(), draft(job, definition, List.of(clear("action"))), "fixture-token");
    VerifiedFacts verified = reader.read(1L, JobBinding.from(done));
    long audits = count("audit_logs");
    long facts = count("legacy_export_artifact_facts");
    List<Map<String, Object>> jobBefore = jdbc.queryForList("SELECT * FROM export_jobs");
    clearInvocations(objectStore, metrics);

    policy.review(1L, verified);

    verifyNoInteractions(objectStore, metrics);
    assertThat(count("audit_logs")).isEqualTo(audits);
    assertThat(count("legacy_export_artifact_facts")).isEqualTo(facts);
    assertThat(jdbc.queryForList("SELECT * FROM export_jobs")).isEqualTo(jobBefore);
    verify(queries, times(1)).resolveForExportIfPresent("policy-ok");
    verify(projection, times(1)).plan("audit-logs", List.of("action"));
  }

  @ParameterizedTest
  @ValueSource(strings = {"deleted", "unpublished", "export-disabled", "replaced", "kind", "ref"})
  void definitionIdentityChangesAreDenied(String variant) {
    QueryDefinition definition = definition(1L, "policy-id", "{\"fields\":[\"action\"]}");
    VerifiedFacts verified = captured(1L, definition, scope(null), List.of(clear("action")));

    switch (variant) {
      case "deleted" -> definitions.deleteById(definition.getId());
      case "unpublished" -> {
        definition.setStatus("DRAFT");
        definitions.saveAndFlush(definition);
      }
      case "export-disabled" -> {
        definition.setExportAllowed(false);
        definitions.saveAndFlush(definition);
      }
      case "replaced" -> {
        definitions.deleteById(definition.getId());
        definition(1L, "policy-id", "{\"fields\":[\"action\"]}");
      }
      case "kind" -> {
        definition.setSourceKind("SQL_READONLY");
        definitions.saveAndFlush(definition);
      }
      case "ref" -> {
        definition.setSourceRef("players");
        definitions.saveAndFlush(definition);
      }
      default -> throw new IllegalArgumentException(variant);
    }

    assertReason(() -> policy.review(1L, verified), "DOWNLOAD_REVALIDATION_DENIED");
  }

  @Test
  void versionAndSpecChangeWithStillCompatibleRulesIsAllowed() {
    QueryDefinition definition = definition(1L, "policy-version", "{\"fields\":[\"action\"]}");
    VerifiedFacts verified = captured(1L, definition, scope(null), List.of(clear("action")));

    definition.setDefinitionJson("{\"fields\":[\"action\",\"id\"]}");
    definition = definitions.saveAndFlush(definition);
    assertThat(definition.getVersion()).isEqualTo(1L);

    policy.review(1L, verified);
    verify(queries, times(1)).resolveForExportIfPresent("policy-version");
  }

  @Test
  void platformFallbackStillMatchesAndAnOwnDefinitionShadowsIt() {
    QueryDefinition platform = definition(1L, "policy-fallback", "{\"fields\":[\"action\"]}");
    VerifiedFacts verified = captured(2L, platform, scope(null), List.of(clear("action")));
    TenantContext.set(2L);
    authenticate("duty", 2L);

    policy.review(2L, verified);

    definition(2L, "policy-fallback", "{\"fields\":[\"action\"]}");
    assertReason(() -> policy.review(2L, verified), "DOWNLOAD_REVALIDATION_DENIED");
  }

  @Test
  void artifactScopeAllowlistIsExactAndNarrowingDeniesWhileWideningAllows() {
    QueryDefinition definition = definition(1L, "policy-scope", "{\"fields\":[\"action\"]}");
    VerifiedFacts verified = captured(1L, definition, scope(10L), List.of(clear("action")));

    definition.setAllowedGameIds("10");
    definition = definitions.saveAndFlush(definition);
    policy.review(1L, verified);

    definition.setAllowedGameIds("10,20");
    definition = definitions.saveAndFlush(definition);
    policy.review(1L, verified);

    definition.setAllowedGameIds("20");
    definition = definitions.saveAndFlush(definition);
    assertReason(() -> policy.review(1L, verified), "DOWNLOAD_REVALIDATION_DENIED");

    definition.setAllowedGameIds(null);
    definition = definitions.saveAndFlush(definition);
    policy.review(1L, verified);

    definition.setAllowedGameIds("010");
    definitions.saveAndFlush(definition);
    assertReason(() -> policy.review(1L, verified), "DOWNLOAD_REVALIDATION_DENIED");
  }

  @Test
  void requestScopeContextNeverReplacesTheCapturedArtifactScope() {
    QueryDefinition definition = definition(1L, "policy-header", "{\"fields\":[\"action\"]}");
    definition.setAllowedGameIds("10");
    definitions.saveAndFlush(definition);
    VerifiedFacts inScope = captured(1L, definition, scope(10L), List.of(clear("action")));
    VerifiedFacts withoutScope = captured(1L, definition, scope(null), List.of(clear("action")));

    TenantContext.setGame(999L);
    policy.review(1L, inScope);

    TenantContext.setGame(10L);
    assertReason(() -> policy.review(1L, withoutScope), "DOWNLOAD_REVALIDATION_DENIED");
  }

  @Test
  void everyCurrentlySelectedFieldNeedsViewIncludingColumnsOutsideTheArtifact() {
    QueryDefinition definition = definition(1L, "policy-view", "{\"fields\":[\"action\",\"target\"]}");
    VerifiedFacts verified = captured(1L, definition, scope(null), List.of(clear("action")));
    FieldPolicy target = fieldPolicy(1L, "target", true, false, null);
    target.setViewPermission("target:read");
    fieldPolicies.saveAndFlush(target);

    when(authorization.has(any(), eq("target:read"))).thenReturn(false);
    assertReason(() -> policy.review(1L, verified), "DOWNLOAD_REVALIDATION_DENIED");

    when(authorization.has(any(), eq("target:read"))).thenReturn(true);
    policy.review(1L, verified);
  }

  @Test
  void aCapturedColumnWithoutExportPermissionIsDenied() {
    QueryDefinition definition = definition(1L, "policy-export", "{\"fields\":[\"action\"]}");
    VerifiedFacts verified = captured(1L, definition, scope(null), List.of(clear("action")));
    FieldPolicy action = fieldPolicy(1L, "action", true, false, null);
    action.setExportPermission("action:export");
    fieldPolicies.saveAndFlush(action);

    when(authorization.has(any(), eq("action:export"))).thenReturn(false);
    assertReason(() -> policy.review(1L, verified), "DOWNLOAD_REVALIDATION_DENIED");

    when(authorization.has(any(), eq("action:export"))).thenReturn(true);
    policy.review(1L, verified);
  }

  @Test
  void aCapturedColumnRemovedFromTheCurrentFieldSetIsDenied() {
    QueryDefinition definition = definition(1L, "policy-selected", "{\"fields\":[\"action\"]}");
    VerifiedFacts verified = captured(1L, definition, scope(null), List.of(clear("action")));

    definition.setDefinitionJson("{\"fields\":[\"id\"]}");
    definitions.saveAndFlush(definition);

    assertReason(() -> policy.review(1L, verified), "DOWNLOAD_REVALIDATION_DENIED");
  }

  static Stream<Arguments> renderingMatrix() {
    return Stream.of(
        Arguments.of(ExportColumnRule.CLEAR, null, "ABSENT", null, null),
        Arguments.of(ExportColumnRule.CLEAR, null, "DISABLED", null, null),
        Arguments.of(ExportColumnRule.CLEAR, null, "CLEAR", null, null),
        Arguments.of(ExportColumnRule.CLEAR, null, "MASKED", "FULL", "DOWNLOAD_REGENERATION_REQUIRED"),
        Arguments.of(ExportColumnRule.MASKED, "PHONE", "ABSENT", null, null),
        Arguments.of(ExportColumnRule.MASKED, "PHONE", "DISABLED", null, null),
        Arguments.of(ExportColumnRule.MASKED, "PHONE", "CLEAR", null, null),
        Arguments.of(ExportColumnRule.MASKED, "PHONE", "MASKED", "PHONE", null),
        Arguments.of(ExportColumnRule.MASKED, "FULL", "MASKED", "PHONE", "DOWNLOAD_REGENERATION_REQUIRED"),
        Arguments.of(ExportColumnRule.MASKED, "PHONE", "MASKED", "FULL", "DOWNLOAD_REGENERATION_REQUIRED"),
        Arguments.of(ExportColumnRule.MASKED, "FULL", "MASKED", "FULL", null));
  }

  @ParameterizedTest
  @MethodSource("renderingMatrix")
  void capturedAndCurrentRulesFollowTheApprovedMatrix(
      String factEffect, String factPattern, String currentKind, String currentPattern, String rejection) {
    QueryDefinition definition = definition(1L, "policy-matrix", "{\"fields\":[\"action\"]}");
    VerifiedFacts verified =
        captured(1L, definition, scope(null), List.of(rule("action", factEffect, factPattern)));
    currentPolicy(currentKind, currentPattern);

    if (rejection == null) policy.review(1L, verified);
    else assertReason(() -> policy.review(1L, verified), rejection);
  }

  @Test
  void b0ReadsOnlyTheCurrentRuleSoTightenThenRestoreAllowsAgain() {
    QueryDefinition definition = definition(1L, "policy-b0", "{\"fields\":[\"action\"]}");
    VerifiedFacts verified = captured(1L, definition, scope(null), List.of(clear("action")));
    FieldPolicy action = fieldPolicy(1L, "action", true, true, "FULL");

    assertReason(() -> policy.review(1L, verified), "DOWNLOAD_REGENERATION_REQUIRED");

    action.setMasked(false);
    action.setMaskPattern(null);
    fieldPolicies.saveAndFlush(action);
    policy.review(1L, verified);
  }

  @Test
  void anApprovedGrantLiftsTheInteractiveDecisionButNotTheCapturedPlan() {
    QueryDefinition definition = definition(1L, "policy-grant", "{\"fields\":[\"action\"]}");
    VerifiedFacts verified = captured(1L, definition, scope(null), List.of(clear("action")));
    FieldPolicy action = fieldPolicy(1L, "action", true, true, "FULL");
    DecryptionGrant grant = new DecryptionGrant();
    grant.setTenantId(1L);
    grant.setFieldPolicyId(action.getId());
    grant.setResourceKind("audit-logs");
    grant.setResourceId("artifact-1");
    grant.setReason("incident review");
    grant.setGrantedTo("owner");
    grant.setApprovedBy("approver");
    grant.setStatus("APPROVED");
    grant.setExpiresAt(Instant.now().plusSeconds(3600));
    grants.save(grant);

    assertThat(fieldPolicyService.decide("audit-logs", "action", FieldPolicyService.Action.EXPORT).masked())
        .as("an approved grant lifts masking for interactive decisions")
        .isFalse();
    assertReason(() -> policy.review(1L, verified), "DOWNLOAD_REGENERATION_REQUIRED");
  }

  @ParameterizedTest
  @ValueSource(strings = {"broken-json", "unknown-field", "unregistered-source"})
  void anUninterpretableCurrentDefinitionIsClassifiedSeparately(String variant) {
    QueryDefinition definition = definition(1L, "policy-broken", "{\"fields\":[\"action\"]}");
    switch (variant) {
      case "broken-json" -> definition.setDefinitionJson("{");
      case "unknown-field" -> definition.setDefinitionJson("{\"fields\":[\"nope\"]}");
      case "unregistered-source" -> definition.setSourceRef("ghost-source");
      default -> throw new IllegalArgumentException(variant);
    }
    definitions.saveAndFlush(definition);
    VerifiedFacts verified = captured(1L, definition, scope(null), List.of(clear("action")));

    assertReason(() -> policy.review(1L, verified), "DOWNLOAD_DEFINITION_INVALID");
  }

  static Stream<Arguments> definitionDispatches() {
    return Stream.of(
        Arguments.of("JPA", "audit-logs"),
        Arguments.of("SQL_READONLY", "42"),
        Arguments.of("HTTP_JSON", "42"));
  }

  /**
   * A persisted JSON literal {@code null} is a document that cannot be interpreted as a definition,
   * not a runtime defect: every field-set dispatch must answer the same typed reason as a
   * syntactically broken document, with no object read and no success side effect.
   */
  @ParameterizedTest
  @MethodSource("definitionDispatches")
  void aJsonLiteralNullDefinitionIsInvalidInEveryDispatch(String kind, String sourceRef) {
    QueryDefinition definition = definition(1L, "policy-json-null", "{\"fields\":[\"action\"]}");
    definition.setSourceKind(kind);
    definition.setSourceRef(sourceRef);
    definition = definitions.saveAndFlush(definition);
    VerifiedFacts verified = captured(1L, definition, scope(null), List.of(clear("action")));

    policy.review(1L, verified);

    // Same row and identity, committed outside the review call: only the document body changes.
    definition.setDefinitionJson("{");
    definition = definitions.saveAndFlush(definition);
    assertReason(() -> policy.review(1L, verified), "DOWNLOAD_DEFINITION_INVALID");

    definition.setDefinitionJson("null");
    definitions.saveAndFlush(definition);
    assertReason(() -> policy.review(1L, verified), "DOWNLOAD_DEFINITION_INVALID");
  }

  @Test
  void storeFailuresKeepTheirOwnIdentity() {
    QueryDefinition definition = definition(1L, "policy-store", "{\"fields\":[\"action\"]}");
    VerifiedFacts verified = captured(1L, definition, scope(null), List.of(clear("action")));
    DataAccessResourceFailureException lookup = new DataAccessResourceFailureException("fixture definition store down");
    doThrow(lookup).when(queries).resolveForExportIfPresent("policy-store");
    assertThatThrownBy(() -> policy.review(1L, verified)).isSameAs(lookup);

    reset(queries);
    DataAccessResourceFailureException plan = new DataAccessResourceFailureException("fixture policy store down");
    doThrow(plan).when(projection).plan(any(), any());
    assertThatThrownBy(() -> policy.review(1L, verified)).isSameAs(plan);
  }

  @Test
  void oneResolutionIsConsumedEvenWhenTheDefinitionChangesMidCall() {
    QueryDefinition definition = definition(1L, "policy-once", "{\"fields\":[\"action\"]}");
    VerifiedFacts verified = captured(1L, definition, scope(null), List.of(clear("action")));
    doAnswer(
            invocation -> {
              Object value = invocation.callRealMethod();
              jdbc.update("UPDATE query_definitions SET allowed_game_ids='999' WHERE id=?", definition.getId());
              return value;
            })
        .when(queries)
        .resolveForExportIfPresent("policy-once");

    policy.review(1L, verified);
    verify(queries, times(1)).resolveForExportIfPresent("policy-once");

    assertReason(() -> policy.review(1L, verified), "DOWNLOAD_REVALIDATION_DENIED");
  }

  @ParameterizedTest
  @ValueSource(strings = {"SQL_READONLY", "HTTP_JSON"})
  void externalFieldDispatchIsReusedWithoutExecutingTheSource(String kind) {
    QueryDefinition definition = definition(1L, "policy-external", "{\"fields\":[\"action\",\"id\"]}");
    definition.setSourceKind(kind);
    definition.setSourceRef("42");
    definitions.saveAndFlush(definition);
    VerifiedFacts verified =
        captured(1L, definition, scope(null), List.of(clear("action"), clear("id")));
    clearInvocations(dataSources, execution);

    policy.review(1L, verified);

    verifyNoInteractions(dataSources, execution);
  }

  private QueryDefinition definition(long tenant, String key, String json) {
    QueryDefinition definition = new QueryDefinition();
    definition.setTenantId(tenant);
    definition.setQueryKey(key);
    definition.setName(key);
    definition.setSourceKind("JPA");
    definition.setSourceRef("audit-logs");
    definition.setDefinitionJson(json);
    definition.setStatus("PUBLISHED");
    definition.setExportAllowed(true);
    return definitions.saveAndFlush(definition);
  }

  private FieldPolicy fieldPolicy(
      long tenant, String field, boolean enabled, boolean masked, String pattern) {
    FieldPolicy policy = new FieldPolicy();
    policy.setTenantId(tenant);
    policy.setResourceKind("audit-logs");
    policy.setFieldName(field);
    policy.setEnabled(enabled);
    policy.setMasked(masked);
    policy.setMaskPattern(pattern);
    return fieldPolicies.saveAndFlush(policy);
  }

  private void currentPolicy(String kind, String pattern) {
    switch (kind) {
      case "ABSENT" -> { }
      case "DISABLED" -> fieldPolicy(1L, "action", false, false, null);
      case "CLEAR" -> fieldPolicy(1L, "action", true, false, null);
      case "MASKED" -> fieldPolicy(1L, "action", true, true, pattern);
      default -> throw new IllegalArgumentException(kind);
    }
  }

  private ExportJob running(long tenant, String key) {
    ExportJob job = new ExportJob();
    job.setTenantId(tenant);
    job.setQueryKey(key);
    job.setFormat("CSV");
    job.setStatus(ExportJob.RUNNING);
    return jobs.saveAndFlush(job);
  }

  private LegacyExportArtifactDraft draft(
      ExportJob job, QueryDefinition definition, List<ExportColumnRule> rules) {
    return factory.capture(
        job,
        ResolvedDefinition.of(definition),
        ExportProjectionPlan.of(1, rules),
        rules.stream().map(ExportColumnRule::field).toList(),
        Map.of("page", 0),
        Map.of(),
        scope(null),
        "exports/" + job.getId(),
        "fixture-mark",
        "action\r\nvalue\r\n".getBytes(StandardCharsets.UTF_8),
        1);
  }

  /** Minimal legal fixture: a real job, a real facts row and the real facts reader. */
  private VerifiedFacts captured(
      long jobTenant,
      QueryDefinition definition,
      LegacyExportArtifactFacts.ArtifactScope scope,
      List<ExportColumnRule> rules) {
    ExportJob job = new ExportJob();
    job.setTenantId(jobTenant);
    job.setQueryKey(definition.getQueryKey());
    job.setFormat("CSV");
    job.setStatus(ExportJob.RUNNING);
    job = jobs.saveAndFlush(job);
    LegacyExportArtifactDraft draft =
        factory.capture(
            job,
            ResolvedDefinition.of(definition),
            ExportProjectionPlan.of(1, rules),
            rules.stream().map(ExportColumnRule::field).toList(),
            Map.of(),
            Map.of(),
            scope,
            "exports/" + job.getId(),
            "fixture-mark",
            "action\r\nvalue\r\n".getBytes(StandardCharsets.UTF_8),
            1);
    return persist(draft.factsAt(Instant.parse("2026-10-29T00:00:00.123456Z")));
  }

  private VerifiedFacts persist(LegacyExportArtifactFacts value) {
    LegacyExportArtifactPayload payload = LegacyExportArtifactFactsCodec.encode(value);
    LegacyExportArtifactFact row = new LegacyExportArtifactFact();
    row.setTenantId(value.identity().tenantId());
    row.setExportJobId(value.identity().exportJobId());
    row.setSchemaVersion(value.schemaVersion());
    row.setGeneratedAt(value.generation().generatedAt());
    row.setPayloadJson(new String(payload.copyPayload(), StandardCharsets.UTF_8));
    row.setPayloadSha256(payload.sha256());
    row = factRows.saveAndFlush(row);

    ExportJob job =
        jobs.findByTenantIdAndId(value.identity().tenantId(), value.identity().exportJobId())
            .orElseThrow();
    job.setArtifactFactsId(row.getId());
    job.setStatus(ExportJob.SUCCEEDED);
    job.setObjectKey(value.identity().objectKey());
    job.setWatermark(value.identity().watermark());
    job = jobs.saveAndFlush(job);
    return reader.read(value.identity().tenantId(), JobBinding.from(job));
  }

  private static LegacyExportArtifactFacts.ArtifactScope scope(Long game) {
    return new LegacyExportArtifactFacts.ArtifactScope(
        new LegacyArtifactScope(game, null, null), null, null, null);
  }

  private static ExportColumnRule clear(String field) {
    return new ExportColumnRule(field, ExportColumnRule.CLEAR, null, ExportColumnRule.PRESENT);
  }

  private static ExportColumnRule rule(String field, String effect, String pattern) {
    return ExportColumnRule.MASKED.equals(effect)
        ? new ExportColumnRule(field, ExportColumnRule.MASKED, pattern, ExportColumnRule.PRESENT)
        : clear(field);
  }

  private void authenticate(String name, long tenant) {
    UsernamePasswordAuthenticationToken authentication =
        new UsernamePasswordAuthenticationToken(name, null, List.of());
    authentication.setDetails(tenant);
    SecurityContextHolder.getContext().setAuthentication(authentication);
  }

  private long count(String table) {
    return jdbc.queryForObject("SELECT COUNT(*) FROM " + table, Long.class);
  }

  private void assertReason(Runnable call, String reason) {
    long audits = count("audit_logs");
    long facts = count("legacy_export_artifact_facts");
    clearInvocations(objectStore, metrics);
    assertThatThrownBy(call::run)
        .isInstanceOfSatisfying(
            LegacyExportDownloadPolicyException.class,
            error -> assertThat(error.reason().name()).isEqualTo(reason))
        .hasMessage(reason);
    verifyNoInteractions(objectStore, metrics);
    assertThat(count("audit_logs")).isEqualTo(audits);
    assertThat(count("legacy_export_artifact_facts")).isEqualTo(facts);
  }
}
