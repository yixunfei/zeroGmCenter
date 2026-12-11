package com.gmweb.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.gmweb.model.DataSource;
import com.gmweb.model.ExportJob;
import com.gmweb.model.QueryDefinition;
import com.gmweb.platform.ObjectStore;
import com.gmweb.repo.DataSourceRepository;
import com.gmweb.repo.ExportJobRepository;
import com.gmweb.repo.QueryDefinitionRepository;
import com.gmweb.security.AuthorizationService;
import com.gmweb.security.TenantContext;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.boot.test.mock.mockito.SpyBean;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import reactor.core.publisher.Mono;

/** H2 gate for the definition-binding slice: one resolution feeds checks, dispatch and receipt. */
@SpringBootTest(
    properties = {
      "spring.datasource.url=jdbc:h2:mem:legacy-definition-binding;MODE=MySQL;DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=10000",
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
class LegacyDefinitionBindingTest {
  @Autowired ExportJobService service;
  @Autowired QueryDefinitionRepository definitions;
  @Autowired ExportJobRepository jobs;
  @Autowired JdbcTemplate jdbc;
  @SpyBean QueryEngineService queries;
  @SpyBean DataSourceQueryService dataSourceQueries;
  @MockBean AuthorizationService authorization;
  @SpyBean LegacyExportExecutionSubjectService subject;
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
    org.mockito.Mockito.doReturn(LegacyExportExecutionSubjectService.Decision.ALLOWED)
        .when(subject).review(any(), any(), any(), any());
    reset(queries, dataSourceQueries);
    TenantContext.set(1L);
    TenantContext.setActor("owner");
    jdbc.update("DELETE FROM export_jobs");
    jdbc.update("DELETE FROM audit_logs");
    jdbc.update("DELETE FROM query_definitions");
    jdbc.update("DELETE FROM tenants WHERE id <> 1");
  }

  @AfterEach
  void clear() {
    reset(queries, dataSourceQueries);
    TenantContext.clear();
  }

  @Test
  void workerExecutesCapturedDefinitionWhenRepositoryChangesAfterResolution() {
    QueryDefinition definition = definition("binding", 1L, "JPA", "audit-logs", "{\"fields\":[\"action\"]}");
    jdbc.update(
        "INSERT INTO audit_logs(tenant_id,operator,action,created_at)"
            + " VALUES(1,'private','kept',DATEADD('SECOND',-2,CURRENT_TIMESTAMP))");
    ExportJob job = accepted("binding");

    AtomicReference<ResolvedDefinition> captured = new AtomicReference<>();
    doAnswer(
            invocation -> {
              ResolvedDefinition value = (ResolvedDefinition) invocation.callRealMethod();
              captured.set(value);
              jdbc.update(
                  "UPDATE query_definitions SET definition_json=?, source_ref=?, source_kind=?,"
                      + " allowed_game_ids=? WHERE id=?",
                  "{\"fields\":[\"operator\"]}",
                  "players",
                  "SQL_READONLY",
                  "10",
                  definition.getId());
              return value;
            })
        .when(queries)
        .resolveForExport("binding");
    // 受理期 requirePublished 也会解析一次；这里只统计 worker 的解析次数。
    org.mockito.Mockito.clearInvocations(queries);

    ExportJob result = service.run(job.getId());

    assertThat(result.getStatus()).isEqualTo(ExportJob.SUCCEEDED);
    ArgumentCaptor<byte[]> bytes = ArgumentCaptor.forClass(byte[].class);
    verify(objectStore).put(anyString(), bytes.capture(), eq("text/csv"));
    String csv = new String(bytes.getValue(), StandardCharsets.UTF_8);
    assertThat(csv).contains("kept").doesNotContain("private");
    assertThat(captured.get().sourceRef()).isEqualTo("audit-logs");
    assertThat(captured.get().sourceKind()).isEqualTo(QuerySourceKind.JPA);
    assertThat(captured.get().allowedGameIds()).isNull();
    verify(queries, org.mockito.Mockito.times(1)).resolveForExport("binding");
    ResolvedDefinition first = captured.get();

    reset(queries);
    ResolvedDefinition next = queries.resolveForExport("binding");
    assertThat(next.sourceRef()).isEqualTo("players");
    assertThat(next.sourceKind()).isEqualTo(QuerySourceKind.SQL_READONLY);
    assertThat(next.allowedGameIds()).isEqualTo("10");
    assertThat(next.specSha256()).isNotEqualTo(first.specSha256());
  }

  @Test
  void workerKeepsTenantOneFallbackValueWhenOwnTenantPublishesLater() {
    definition("fallback-query", 1L, "JPA", "audit-logs", "{\"fields\":[\"action\"]}");
    jdbc.update(
        "INSERT INTO tenants(id,tenant_key,name,status) VALUES(2,'tenant-2','Tenant 2','ACTIVE')");
    jdbc.update(
        "INSERT INTO audit_logs(tenant_id,operator,action,created_at)"
            + " VALUES(2,'private','fallback-kept',DATEADD('SECOND',-2,CURRENT_TIMESTAMP))");
    TenantContext.set(2L);
    ExportJob job = accepted("fallback-query");

    AtomicReference<ResolvedDefinition> captured = new AtomicReference<>();
    doAnswer(
            invocation -> {
              ResolvedDefinition value = (ResolvedDefinition) invocation.callRealMethod();
              captured.set(value);
              definition("fallback-query", 2L, "JPA", "players", "{\"fields\":[\"nickname\"]}");
              return value;
            })
        .when(queries)
        .resolveForExport("fallback-query");

    ExportJob result = service.run(job.getId());

    assertThat(result.getStatus()).isEqualTo(ExportJob.SUCCEEDED);
    assertThat(captured.get().tenantId()).isEqualTo(1L);
    assertThat(captured.get().sourceRef()).isEqualTo("audit-logs");
    ArgumentCaptor<byte[]> bytes = ArgumentCaptor.forClass(byte[].class);
    verify(objectStore).put(anyString(), bytes.capture(), eq("text/csv"));
    assertThat(new String(bytes.getValue(), StandardCharsets.UTF_8))
        .contains("fallback-kept")
        .doesNotContain("private");

    TenantContext.set(2L);
    reset(queries);
    ResolvedDefinition next = queries.resolveForExport("fallback-query");
    assertThat(next.tenantId()).isEqualTo(2L);
    assertThat(next.sourceRef()).isEqualTo("players");
  }

  @Test
  void workerFailsWhenGameAllowlistIsNarrowedAfterAdmission() {
    QueryDefinition definition = definition("scope-game", 1L, "JPA", "audit-logs", "{\"fields\":[\"action\"]}");
    definition.setAllowedGameIds("20");
    definition = definitions.save(definition);
    TenantContext.setGame(20L);
    ExportJob job = accepted("scope-game");

    definition.setAllowedGameIds("10");
    definitions.save(definition);

    ExportJob result = service.run(job.getId());

    assertThat(result.getStatus()).isEqualTo(ExportJob.FAILED);
    assertThat(result.getFailureReason()).contains("not available in the current scope");
    verify(objectStore, never()).put(anyString(), any(), anyString());
    assertThat(successAuditCount(job.getId())).isZero();
  }

  @Test
  void workerFailsWhenZoneAllowlistTurnsNonNullWithNullArtifactScope() {
    QueryDefinition definition = definition("scope-zone", 1L, "JPA", "audit-logs", "{\"fields\":[\"action\"]}");
    definition = definitions.save(definition);
    ExportJob job = accepted("scope-zone");

    definition.setAllowedZoneIds("7");
    definitions.save(definition);

    ExportJob result = service.run(job.getId());

    assertThat(result.getStatus()).isEqualTo(ExportJob.FAILED);
    assertThat(result.getFailureReason()).contains("not available in the current scope");
    verify(objectStore, never()).put(anyString(), any(), anyString());
    assertThat(successAuditCount(job.getId())).isZero();
  }

  @Test
  void sqlReadOnlyBranchExecutesAndSelectsFromTheCapturedValue() {
    QueryDefinition definition =
        definition("external-sql", 1L, "SQL_READONLY", "42", "{\"fields\":[\"id\",\"action\"]}");
    dataSource(42L);
    when(execution.execute(eq(42L), any()))
        .thenReturn(
            Mono.<Object>just(
                Map.of(
                    "rows",
                    List.of(Map.of("id", 7, "action", "ext-kept", "operator", "secret")))));
    ExportJob job = accepted("external-sql");

    AtomicReference<ResolvedDefinition> captured = new AtomicReference<>();
    doAnswer(
            invocation -> {
              ResolvedDefinition value = (ResolvedDefinition) invocation.callRealMethod();
              captured.set(value);
              jdbc.update(
                  "UPDATE query_definitions SET definition_json=? WHERE id=?",
                  "{\"fields\":[\"id\"]}",
                  definition.getId());
              return value;
            })
        .when(queries)
        .resolveForExport("external-sql");

    ExportJob result = service.run(job.getId());

    assertThat(result.getStatus()).isEqualTo(ExportJob.SUCCEEDED);
    ArgumentCaptor<byte[]> bytes = ArgumentCaptor.forClass(byte[].class);
    verify(objectStore).put(anyString(), bytes.capture(), eq("text/csv"));
    String csv = new String(bytes.getValue(), StandardCharsets.UTF_8);
    assertThat(csv).contains("ext-kept").doesNotContain("secret");

    ArgumentCaptor<ExternalQueryInput> input = ArgumentCaptor.forClass(ExternalQueryInput.class);
    verify(dataSourceQueries).run(input.capture(), any());
    assertThat(input.getValue().sourceKind()).isEqualTo(QuerySourceKind.SQL_READONLY);
    assertThat(input.getValue().sourceRef()).isEqualTo("42");
    assertThat(input.getValue().definitionJson()).isEqualTo("{\"fields\":[\"id\",\"action\"]}");
    assertThat(captured.get().definitionJson()).isEqualTo("{\"fields\":[\"id\",\"action\"]}");

    assertThat(queries.resolveForExport("external-sql").definitionJson())
        .isEqualTo("{\"fields\":[\"id\"]}");
  }

  @Test
  void httpJsonBranchExecutesAndSelectsFromTheCapturedValue() {
    QueryDefinition definition =
        definition("external-http", 1L, "HTTP_JSON", "42", "{\"fields\":[\"id\",\"action\"]}");
    dataSource(42L);
    when(execution.execute(eq(42L), any()))
        .thenReturn(
            Mono.<Object>just(
                Map.of("rows", List.of(Map.of("id", 9, "action", "http-kept", "operator", "secret")))));
    ExportJob job = accepted("external-http");

    AtomicReference<ResolvedDefinition> captured = new AtomicReference<>();
    doAnswer(
            invocation -> {
              ResolvedDefinition value = (ResolvedDefinition) invocation.callRealMethod();
              captured.set(value);
              jdbc.update(
                  "UPDATE query_definitions SET definition_json=? WHERE id=?",
                  "{\"fields\":[\"id\"]}",
                  definition.getId());
              return value;
            })
        .when(queries)
        .resolveForExport("external-http");

    ExportJob result = service.run(job.getId());

    assertThat(result.getStatus()).isEqualTo(ExportJob.SUCCEEDED);
    ArgumentCaptor<byte[]> bytes = ArgumentCaptor.forClass(byte[].class);
    verify(objectStore).put(anyString(), bytes.capture(), eq("text/csv"));
    String csv = new String(bytes.getValue(), StandardCharsets.UTF_8);
    assertThat(csv).contains("http-kept").doesNotContain("secret");

    ArgumentCaptor<ExternalQueryInput> input = ArgumentCaptor.forClass(ExternalQueryInput.class);
    verify(dataSourceQueries).run(input.capture(), any());
    assertThat(input.getValue().sourceKind()).isEqualTo(QuerySourceKind.HTTP_JSON);
    assertThat(input.getValue().definitionJson()).isEqualTo("{\"fields\":[\"id\",\"action\"]}");
    assertThat(captured.get().sourceKind()).isEqualTo(QuerySourceKind.HTTP_JSON);
  }

  private QueryDefinition definition(
      String key, long tenant, String kind, String ref, String spec) {
    QueryDefinition definition = new QueryDefinition();
    definition.setTenantId(tenant);
    definition.setQueryKey(key);
    definition.setName(key);
    definition.setSourceKind(kind);
    definition.setSourceRef(ref);
    definition.setDefinitionJson(spec);
    definition.setStatus("PUBLISHED");
    definition.setExportAllowed(true);
    return definitions.save(definition);
  }

  private ExportJob accepted(String key) {
    ExportJob job = service.request(key, Map.of(), "CSV", "owner");
    service.approve(job.getId(), true, "approver");
    return jobs.findByTenantIdAndId(TenantContext.require(), job.getId()).orElseThrow();
  }

  private void dataSource(long id) {
    DataSource source = new DataSource();
    source.setId(id);
    source.setTenantId(TenantContext.require());
    source.setName("source-" + id);
    source.setEnabled(true);
    when(dataSources.findByTenantIdAndId(TenantContext.require(), id))
        .thenReturn(Optional.of(source));
  }

  private int successAuditCount(long id) {
    return jdbc.queryForObject(
        "SELECT COUNT(*) FROM audit_logs WHERE action='EXPORT_SUCCEEDED' AND detail LIKE ?",
        Integer.class,
        "exportJobId=" + id + ",%");
  }
}
