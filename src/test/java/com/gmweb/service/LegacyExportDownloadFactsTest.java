package com.gmweb.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.*;

import com.gmweb.model.ExportJob;
import com.gmweb.model.LegacyExportArtifactFact;
import com.gmweb.model.QueryDefinition;
import com.gmweb.platform.ObjectStore;
import com.gmweb.repo.DataSourceRepository;
import com.gmweb.repo.ExportJobRepository;
import com.gmweb.repo.LegacyExportArtifactFactRepository;
import com.gmweb.security.AuthorizationService;
import com.gmweb.security.TenantContext;
import com.gmweb.service.LegacyExportDownloadFactsService.JobBinding;
import jakarta.persistence.EntityManager;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

@SpringBootTest(properties = {
    "spring.datasource.url=jdbc:h2:mem:legacy-download-facts;MODE=MySQL;DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=10000",
    "spring.datasource.username=sa", "spring.datasource.password=",
    "spring.jpa.hibernate.ddl-auto=none", "app.data-platform.worker.enabled=false",
    "app.scheduler.enabled=false", "app.scheduler.recovery.enabled=false",
    "app.platform.worker.fixed-delay-ms=3600000", "spring.task.scheduling.enabled=false"
})
class LegacyExportDownloadFactsTest {
  @Autowired LegacyExportDownloadFactsService reader;
  @Autowired LegacyExportArtifactCompletionService completion;
  @Autowired LegacyExportArtifactFactory factory;
  @Autowired LegacyExportArtifactFactRepository facts;
  @Autowired ExportJobRepository jobs;
  @Autowired JdbcTemplate jdbc;
  @Autowired EntityManager entityManager;
  @Autowired PlatformTransactionManager transactionManager;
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
  void setup() {
    TenantContext.clear();
    jdbc.update("DELETE FROM legacy_export_artifact_facts");
    jdbc.update("DELETE FROM export_jobs");
    jdbc.update("MERGE INTO tenants (id,tenant_key,name,status) KEY(id) VALUES (2,'download-facts','download-facts','ACTIVE')");
  }

  @AfterEach
  void clear() { TenantContext.clear(); }

  @ParameterizedTest
  @ValueSource(strings = {"CSV", "JSON"})
  void realCompletionRoundTripIsReadOnlyAndDetached(String format) {
    ExportJob completed = complete(2L, format);
    JobBinding binding = JobBinding.from(completed);
    long auditCount = count("audit_logs");
    List<Map<String, Object>> before = jdbc.queryForList("SELECT * FROM export_jobs");
    List<Map<String, Object>> factsBefore = jdbc.queryForList("SELECT * FROM legacy_export_artifact_facts");
    clearInvocations(objectStore, metrics, authorization);
    TenantContext.set(999L);
    var verified = new TransactionTemplate(transactionManager).execute(status -> {
      entityManager.clear();
      ExportJob fresh = jobs.findByTenantIdAndId(2L, completed.getId()).orElseThrow();
      return reader.read(2L, JobBinding.from(fresh));
    });
    assertThat(verified.facts().identity().format()).isEqualTo(format);
    assertThat(verified.facts().definition().tenantId()).isEqualTo(1L);
    assertThat(verified.facts().definition().version()).isZero();
    assertThat(verified.facts().scope().scope().gameId()).isNull();
    assertThat(verified.factsId()).isEqualTo(binding.artifactFactsId());
    assertThat(verified.payloadSha256()).isEqualTo(row(completed).getPayloadSha256());
    completed.setQueryKey("mutated");
    LegacyExportArtifactFact detached = rowFrom(verified.facts());
    detached.setPayloadJson("changed");
    assertThat(reader.read(2L, binding).facts()).isEqualTo(verified.facts());
    assertThatThrownBy(() -> verified.facts().generation().request().put("x", 1))
        .isInstanceOf(UnsupportedOperationException.class);
    assertThatThrownBy(() -> verified.facts().projection().columns().add("x"))
        .isInstanceOf(UnsupportedOperationException.class);
    assertThat(jdbc.queryForList("SELECT * FROM export_jobs")).isEqualTo(before);
    assertThat(jdbc.queryForList("SELECT * FROM legacy_export_artifact_facts")).isEqualTo(factsBefore);
    assertThat(count("audit_logs")).isEqualTo(auditCount);
    verifyNoInteractions(objectStore, metrics, authorization);
  }

  @Test
  void realHistoricalMissingAndCrossTenantWrongLinkAndOrphan() {
    ExportJob historical = running(1L, "CSV");
    assertReason(() -> reader.read(1L, JobBinding.from(historical)), "DOWNLOAD_FACTS_REQUIRED");
    ExportJob other = complete(2L, "CSV");
    ExportJob local = complete(1L, "CSV");
    jdbc.update("UPDATE export_jobs SET artifact_facts_id=? WHERE id=?", other.getArtifactFactsId(), local.getId());
    assertReason(() -> reader.read(1L, JobBinding.from(jobs.findByTenantIdAndId(1L, local.getId()).orElseThrow())), "DOWNLOAD_FACTS_INVALID");
    jdbc.update("UPDATE export_jobs SET artifact_facts_id=NULL WHERE id=?", local.getId());
    assertReason(() -> reader.read(1L, JobBinding.from(jobs.findByTenantIdAndId(1L, local.getId()).orElseThrow())), "DOWNLOAD_FACTS_INVALID");
    assertThat(reader.read(2L, JobBinding.from(other)).factsId()).isEqualTo(other.getArtifactFactsId());
    assertThat(count("legacy_export_artifact_facts")).isEqualTo(2);
  }

  @ParameterizedTest
  @ValueSource(strings = {"tenant", "job", "query", "format", "object", "watermark"})
  void validlyReencodedIdentityTamperingStillFails(String field) {
    ExportJob job = complete(2L, "CSV");
    var original = reader.read(2L, JobBinding.from(job)).facts();
    var i = original.identity();
    var identity = new LegacyExportArtifactFacts.Identity(
        field.equals("tenant") ? 1 : i.tenantId(), field.equals("job") ? i.exportJobId() + 1 : i.exportJobId(),
        field.equals("query") ? "other" : i.queryKey(), field.equals("format") ? "JSON" : i.format(),
        field.equals("object") ? "other-object" : i.objectKey(), field.equals("watermark") ? "other-mark" : i.watermark());
    var d = original.definition();
    var definition = new LegacyExportArtifactFacts.Definition(d.id(), d.tenantId(), d.version(),
        identity.queryKey(), d.sourceKind(), d.sourceRef(), d.specSha256());
    var content = new LegacyExportArtifactFacts.Content(original.content().sha256(), original.content().length(),
        LegacyExportArtifactFacts.contentTypeFor(identity.format()));
    var tampered = new LegacyExportArtifactFacts(1, identity, definition, original.generation(),
        original.scope(), original.projection(), content);
    var encoded = LegacyExportArtifactFactsCodec.encode(tampered);
    assertThat(LegacyExportArtifactFactsCodec.decode(encoded)).isEqualTo(tampered);
    jdbc.update("UPDATE legacy_export_artifact_facts SET payload_json=?,payload_sha256=? WHERE id=?",
        new String(encoded.copyPayload(), StandardCharsets.UTF_8), encoded.sha256(), job.getArtifactFactsId());
    assertReason(() -> reader.read(2L, JobBinding.from(job)), "DOWNLOAD_FACTS_INVALID");
  }

  @ParameterizedTest
  @ValueSource(strings = {"dangling", "wrong-id", "row-tenant", "row-job", "schema", "time", "null-time",
      "null-payload", "empty", "blank", "broken", "schema-version", "plan-version", "plan-digest",
      "noncanonical", "digest", "digest-null", "digest-shape", "oversize", "utf8-oversize", "surrogate"})
  void corruptStoredRowsFailClosed(String variant) {
    var value = fixture();
    var row = rowFrom(value);
    switch (variant) {
      case "wrong-id" -> row.setId(10L);
      case "row-tenant" -> row.setTenantId(3L);
      case "row-job" -> row.setExportJobId(4L);
      case "schema" -> row.setSchemaVersion(2);
      case "time" -> row.setGeneratedAt(row.getGeneratedAt().plusNanos(1));
      case "null-time" -> row.setGeneratedAt(null);
      case "null-payload" -> row.setPayloadJson(null);
      case "empty" -> row.setPayloadJson("");
      case "blank" -> row.setPayloadJson(" ");
      case "broken" -> row.setPayloadJson("{");
      case "schema-version" -> row.setPayloadJson(row.getPayloadJson().replace("\"schemaVersion\":1", "\"schemaVersion\":2"));
      case "plan-version" -> row.setPayloadJson(row.getPayloadJson().replace("\"planVersion\":1", "\"planVersion\":2"));
      case "plan-digest" -> row.setPayloadJson(row.getPayloadJson().replace(value.projection().planSha256(), "0".repeat(64)));
      case "noncanonical" -> row.setPayloadJson(" " + row.getPayloadJson());
      case "oversize" -> row.setPayloadJson("a".repeat(262145));
      case "utf8-oversize" -> row.setPayloadJson("\u4e2d".repeat(90000));
      case "surrogate" -> row.setPayloadJson("\ud800");
      default -> { }
    }
    if (row.getPayloadJson() != null) row.setPayloadSha256(ExportProjectionPlan.sha256(row.getPayloadJson().getBytes(StandardCharsets.UTF_8)));
    if (variant.equals("digest")) row.setPayloadSha256("0".repeat(64));
    if (variant.equals("digest-null")) row.setPayloadSha256(null);
    if (variant.equals("digest-shape")) row.setPayloadSha256("invalid");
    // Nulls/dangling links cannot pass the real H2 constraints; only this narrow fake supplies them.
    var repo = mock(LegacyExportArtifactFactRepository.class);
    when(repo.findByTenantIdAndExportJobId(2L, 3L)).thenReturn(variant.equals("dangling") ? Optional.empty() : Optional.of(row));
    var service = new LegacyExportDownloadFactsService(repo);
    assertReason(() -> service.read(2L, binding(value)), "DOWNLOAD_FACTS_INVALID");
    verify(repo).findByTenantIdAndExportJobId(2L, 3L);
    verifyNoMoreInteractions(repo);
  }

  @Test
  void invalidJobBindingsDoNotProbeAndDatabaseFailureIsUnchanged() {
    var repo = mock(LegacyExportArtifactFactRepository.class);
    var service = new LegacyExportDownloadFactsService(repo);
    var good = binding(fixture());
    for (JobBinding bad : List.of(
        new JobBinding(null, 3L, 9L, "audit", "CSV", "o", "w"),
        new JobBinding(1L, 3L, 9L, "audit", "CSV", "o", "w"),
        new JobBinding(2L, null, 9L, "audit", "CSV", "o", "w"),
        new JobBinding(2L, 0L, 9L, "audit", "CSV", "o", "w"),
        new JobBinding(2L, 3L, -1L, "audit", "CSV", "o", "w"))) {
      assertReason(() -> service.read(2L, bad), "DOWNLOAD_FACTS_INVALID");
    }
    assertReason(() -> service.read(0L, good), "DOWNLOAD_FACTS_INVALID");
    assertReason(() -> service.read(2L, null), "DOWNLOAD_FACTS_INVALID");
    verifyNoInteractions(repo);
    var failure = new DataAccessResourceFailureException("fixture database unavailable");
    when(repo.findByTenantIdAndExportJobId(2L, 3L)).thenThrow(failure);
    assertThatThrownBy(() -> service.read(2L, good)).isSameAs(failure);
  }

  @Test
  void returnedValueSurvivesRepositoryEntityMutation() {
    var value = fixture();
    var row = rowFrom(value);
    var repo = mock(LegacyExportArtifactFactRepository.class);
    when(repo.findByTenantIdAndExportJobId(2L, 3L)).thenReturn(Optional.of(row));
    var service = new LegacyExportDownloadFactsService(repo);
    var result = service.read(2L, binding(value));
    String digest = result.payloadSha256();
    row.setId(123L);
    row.setPayloadJson("{}");
    row.setPayloadSha256("changed");
    assertThat(result.factsId()).isEqualTo(9L);
    assertThat(result.payloadSha256()).isEqualTo(digest);
    assertThat(result.facts()).isEqualTo(value);
    assertReason(() -> service.read(2L, binding(value)), "DOWNLOAD_FACTS_INVALID");
  }

  private ExportJob complete(long tenant, String format) {
    ExportJob job = running(tenant, format);
    return completion.complete(tenant, job.getId(), draft(job, format.equals("JSON")), "fixture-token");
  }

  private ExportJob running(long tenant, String format) {
    ExportJob job = new ExportJob();
    job.setTenantId(tenant);
    job.setQueryKey("audit");
    job.setFormat(format);
    job.setStatus(ExportJob.RUNNING);
    return jobs.saveAndFlush(job);
  }

  private LegacyExportArtifactDraft draft(ExportJob job, boolean childScope) {
    QueryDefinition definition = new QueryDefinition();
    definition.setId(5L);
    definition.setTenantId(1L);
    definition.setVersion(0L);
    definition.setQueryKey("audit");
    definition.setSourceKind("JPA");
    definition.setSourceRef("audit-logs");
    definition.setStatus("PUBLISHED");
    definition.setExportAllowed(true);
    definition.setDefinitionJson("{\"fields\":[\"action\"]}");
    var scope = childScope
        ? new LegacyExportArtifactFacts.ArtifactScope(new LegacyArtifactScope(null, 7L, 8L), 6L, 7L, 6L)
        : new LegacyExportArtifactFacts.ArtifactScope(new LegacyArtifactScope(null, null, null), null, null, null);
    byte[] bytes = (job.getFormat().equals("JSON") ? "[{\"action\":\"kept\"}]" : "action\r\nkept\r\n").getBytes(StandardCharsets.UTF_8);
    return factory.capture(job, ResolvedDefinition.of(definition),
        ExportProjectionPlan.of(1, List.of(new ExportColumnRule("action", "CLEAR", null, "PRESENT"))),
        List.of("action"), Map.of("page", 0), Map.of(), scope, "exports/" + job.getId(), "fixture-mark", bytes, 1);
  }

  private LegacyExportArtifactFacts fixture() {
    ExportJob job = new ExportJob();
    job.setId(3L);
    job.setTenantId(2L);
    job.setQueryKey("audit");
    return draft(job, false).factsAt(Instant.parse("2026-10-29T00:00:00.123456Z"));
  }

  private LegacyExportArtifactFact row(ExportJob job) {
    return facts.findByTenantIdAndExportJobId(job.getTenantId(), job.getId()).orElseThrow();
  }

  private LegacyExportArtifactFact rowFrom(LegacyExportArtifactFacts value) {
    var encoded = LegacyExportArtifactFactsCodec.encode(value);
    var row = new LegacyExportArtifactFact();
    row.setId(9L);
    row.setTenantId(value.identity().tenantId());
    row.setExportJobId(value.identity().exportJobId());
    row.setSchemaVersion(value.schemaVersion());
    row.setGeneratedAt(value.generation().generatedAt());
    row.setPayloadJson(new String(encoded.copyPayload(), StandardCharsets.UTF_8));
    row.setPayloadSha256(encoded.sha256());
    return row;
  }

  private JobBinding binding(LegacyExportArtifactFacts value) {
    var i = value.identity();
    return new JobBinding(i.tenantId(), i.exportJobId(), 9L, i.queryKey(), i.format(), i.objectKey(), i.watermark());
  }

  private long count(String table) {
    return jdbc.queryForObject("SELECT COUNT(*) FROM " + table, Long.class);
  }

  private void assertReason(Runnable call, String reason) {
    assertThatThrownBy(call::run).isInstanceOfSatisfying(LegacyExportDownloadFactsException.class,
        error -> assertThat(error.reason().name()).isEqualTo(reason)).hasMessage(reason);
  }
}
