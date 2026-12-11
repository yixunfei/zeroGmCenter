package com.gmweb.service;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.gmweb.model.*;
import com.gmweb.platform.ObjectStore;
import com.gmweb.repo.*;
import com.gmweb.security.TenantContext;
import java.nio.charset.StandardCharsets;
import java.util.*;
import org.junit.jupiter.api.*;
import org.mockito.ArgumentCaptor;

class ExportJobServiceTest {
  private final com.gmweb.security.AuthorizationService authorization =
      mock(com.gmweb.security.AuthorizationService.class);
  private final DailyExportQuota quotas = mock(DailyExportQuota.class);
  private final ExportJobRepository jobs = mock(ExportJobRepository.class);
  private final QueryEngineService queries = mock(QueryEngineService.class);
  private final ObjectStore objects = mock(ObjectStore.class);
  private final FieldPolicyService fields = mock(FieldPolicyService.class);
  private final LegacyExportProjection projection = mock(LegacyExportProjection.class);
  private final LegacyArtifactScopeCapture scopeCapture = mock(LegacyArtifactScopeCapture.class);
  private final LegacyExportArtifactFactory artifactFactory = new LegacyExportArtifactFactory();
  private final LegacyExportArtifactCompletionService completion =
      mock(LegacyExportArtifactCompletionService.class);
  private final com.gmweb.repo.LegacyExportArtifactSql artifactSql =
      mock(com.gmweb.repo.LegacyExportArtifactSql.class);
  private final LegacyExportDownloadReadService downloads =
      mock(LegacyExportDownloadReadService.class);
  private final QueryDefinition definition = new QueryDefinition();
  private ResolvedDefinition resolved;
  private final com.gmweb.repo.ExportJobApprovalStore approvalStore =
      mock(com.gmweb.repo.ExportJobApprovalStore.class);
  private final LegacyExportApprovalExpiryService approvalExpiry =
      mock(LegacyExportApprovalExpiryService.class);
  private final LegacyExportExecutionSubjectService subject = spy(new LegacyExportExecutionSubjectService(
      mock(org.springframework.jdbc.core.JdbcTemplate.class), mock(jakarta.persistence.EntityManagerFactory.class)));
  private final ExportJobService service =
      new ExportJobService(
          jobs,
          approvalStore,
          approvalExpiry,
          authorization,
          queries,
          objects,
          new ExportQuotaService(quotas),
          fields,
          projection,
          scopeCapture,
          artifactFactory,
          completion,
          artifactSql,
          mock(AuditService.class),
          mock(MetricsService.class),
          downloads);

  @BeforeEach
  void setup() {
    var failureWriter = new LegacyExportFailureService(artifactSql, mock(LegacyApprovalCommitHooks.class));
    // This fixture uses an in-memory fake write, so it cannot produce a real transaction receipt.
    org.springframework.test.util.ReflectionTestUtils.setField(failureWriter, "sourceDispatcher",
        mock(LegacyApprovalSourceDispatcher.class));
    org.springframework.test.util.ReflectionTestUtils.setField(service, "failureWriter", failureWriter);
    org.springframework.test.util.ReflectionTestUtils.setField(service, "executionSubject", subject);
    doReturn(LegacyExportExecutionSubjectService.Decision.ALLOWED)
        .when(subject).review(any(), any(), any(), any());
    TenantContext.set(2L);
    definition.setId(10L);
    definition.setTenantId(2L);
    definition.setQueryKey("audit");
    definition.setSourceKind("JPA");
    definition.setStatus("PUBLISHED");
    definition.setDefinitionJson("{}");
    definition.setSourceRef("audit-logs");
    definition.setExportAllowed(true);
    resolved = ResolvedDefinition.of(definition);
    when(queries.definition("audit")).thenReturn(definition);
    when(queries.resolveForExport("audit")).thenReturn(resolved);
    when(queries.selectedFields(definition)).thenReturn(List.of("action", "operator"));
    when(queries.selectedFields(resolved)).thenReturn(List.of("action", "operator"));
    when(fields.exportableFields("audit-logs", List.of("action", "operator")))
        .thenReturn(Set.of("action"));
    when(projection.plan("audit-logs", List.of("action")))
        .thenReturn(
            ExportProjectionPlan.of(
                1,
                List.of(
                    new ExportColumnRule(
                        "action",
                        ExportColumnRule.CLEAR,
                        null,
                        ExportColumnRule.PRESENT))));
    when(projection.apply(any(), any())).thenAnswer(i -> i.getArgument(1));
    when(jobs.save(any()))
        .thenAnswer(
            i -> {
              ExportJob job = i.getArgument(0);
              job.setId(1L);
              return job;
            });
    when(jobs.claim(eq(2L), eq(1L), any()))
        .thenAnswer(
            invocation -> {
              ExportJob job = jobs.findByTenantIdAndId(2L, 1L).orElseThrow();
              job.setStatus(ExportJob.RUNNING);
              return 1;
            });
    // Minimal in-memory stand-in for the write; the real SQL predicate is tested against H2/MySQL.
    when(artifactSql.markFailed(anyLong(), anyLong(), any()))
        .thenAnswer(
            invocation -> {
              ExportJob job = jobs.findByTenantIdAndId(2L, 1L).orElseThrow();
              if (!ExportJob.RUNNING.equals(job.getStatus())
                  || job.getObjectKey() != null
                  || job.getDownloadToken() != null
                  || job.getArtifactFactsId() != null) return 0;
              job.setStatus(ExportJob.FAILED);
              job.setFailureReason(invocation.getArgument(2));
              return 1;
            });
    when(queries.runResolved(eq(resolved), eq(2L), any(), any()))
        .thenReturn(
            new ResolvedQueryPage(
                resolved,
                new QueryEngineService.QueryPage(
                    List.of("action", "operator"),
                    List.of(Map.of("action", "  =1+1", "operator", "private")),
                    1,
                    0,
                    20,
                    List.of(),
                    false)));
    when(scopeCapture.capture(anyLong(), any()))
        .thenReturn(
            new LegacyExportArtifactFacts.ArtifactScope(
                new LegacyArtifactScope(null, null, null), null, null, null));
    when(completion.complete(eq(2L), eq(1L), any(), anyString()))
        .thenAnswer(
            invocation -> {
              ExportJob job = jobs.findById(1L).orElseThrow();
              job.setStatus(ExportJob.SUCCEEDED);
              return job;
            });
  }

  @AfterEach
  void clear() {
    TenantContext.clear();
  }

  private ExportJob requested(String format) {
    ExportJob job = service.request("audit", Map.of(), format, "alice");
    when(jobs.findByTenantIdAndId(2L, 1L)).thenReturn(Optional.of(job));
    when(approvalStore.current(2L, 1L)).thenReturn(Optional.of(job));
    when(jobs.findById(1L)).thenReturn(Optional.of(job));
    return job;
  }

  @Test
  void failedObjectStorageReleasesQuotaReservation() {
    requested("CSV");
    doThrow(new IllegalStateException("storage unavailable"))
        .when(objects)
        .put(anyString(), any(), anyString());
    assertThat(service.run(1L).getStatus()).isEqualTo(ExportJob.FAILED);
    verify(quotas).release(eq(2L), eq(DailyExportQuota.today()), eq(1L));
  }

  @Test
  void revokedFieldsAreRejectedBeforeQueryExecution() {
    requested("CSV");
    when(fields.exportableFields("audit-logs", List.of("action", "operator"))).thenReturn(Set.of());
    assertThat(service.run(1L).getStatus()).isEqualTo(ExportJob.FAILED);
    verify(queries, never()).runResolved(any(), anyLong(), any(), any());
    verifyNoInteractions(objects);
  }

  @Test
  void revokedRequesterCannotExportAndCallerIdentityIsRestored() {
    requested("CSV");
    TenantContext.setGame(99L);
    TenantContext.setActor("caller");
    doAnswer(
            invocation -> {
              assertThat(TenantContext.actor()).isEqualTo("alice");
              assertThat(((org.springframework.security.core.Authentication) invocation.getArgument(3))
                  .getName()).isEqualTo("alice");
              return LegacyExportExecutionSubjectService.Decision.DENIED;
            })
        .when(subject).review(any(), any(), any(), any());
    assertThat(service.run(1L).getStatus()).isEqualTo(ExportJob.FAILED);
    assertThat(TenantContext.actor()).isEqualTo("caller");
    assertThat(TenantContext.gameId()).isEqualTo(99L);
    verifyNoInteractions(objects);
  }

  @Test
  void jsonIsValidAndExcludesNonExportableFields() throws Exception {
    requested("JSON");
    assertThat(service.run(1L).getStatus()).isEqualTo(ExportJob.SUCCEEDED);
    ArgumentCaptor<byte[]> bytes = ArgumentCaptor.forClass(byte[].class);
    verify(objects).put(anyString(), bytes.capture(), eq("application/json"));
    var json = new ObjectMapper().readTree(bytes.getValue());
    assertThat(json.path("rows").get(0).has("operator")).isFalse();
    assertThat(json.path("rows").get(0).path("action").asText()).isEqualTo("  =1+1");
  }

  @Test
  void csvNeutralizesWhitespacePrefixedFormulasAndUsesActualSourcePolicy() {
    requested("CSV");
    service.run(1L);
    ArgumentCaptor<byte[]> bytes = ArgumentCaptor.forClass(byte[].class);
    verify(objects).put(anyString(), bytes.capture(), eq("text/csv"));
    assertThat(new String(bytes.getValue(), StandardCharsets.UTF_8))
        .contains("'  =1+1")
        .doesNotContain("private");
    verify(projection).plan("audit-logs", List.of("action"));
    verify(projection).apply(any(), any());
  }

  @Test
  void refusesUnsupportedFormatsAndDisabledExports() {
    assertThatThrownBy(() -> service.request("audit", Map.of(), "XML", "alice"))
        .hasMessageContaining("format");
    definition.setExportAllowed(false);
    assertThatThrownBy(() -> service.request("audit", Map.of(), "CSV", "alice"))
        .hasMessageContaining("disabled");
    verifyNoInteractions(objects);
    verifyNoInteractions(downloads);
  }

  @Test
  void downloadFacadesDelegateOnlyToTheSingleReadOwner() {
    var denied =
        new LegacyExportDownloadPolicyException(
            LegacyExportDownloadPolicyException.Reason.DOWNLOAD_REVALIDATION_DENIED);
    when(downloads.read(eq(2L), any())).thenThrow(denied);

    assertThatThrownBy(() -> service.content(11L)).isSameAs(denied);
    assertThatThrownBy(() -> service.download("foreign-token")).isSameAs(denied);

    verify(downloads).read(2L, new LegacyExportDownloadLocator.ById(11L));
    verify(downloads).read(2L, new LegacyExportDownloadLocator.ByToken("foreign-token"));
    verifyNoMoreInteractions(downloads);
    verifyNoInteractions(objects);
  }

  @Test
  void aCommittedSuccessIsNeverRewrittenAsFailed() {
    ExportJob job = requested("CSV");
    job.setStatus(ExportJob.SUCCEEDED);
    clearInvocations(jobs);

    assertThat(service.failUnlessSucceeded(2L, 1L, "late duplicate")).isSameAs(job);
    assertThat(job.getStatus()).isEqualTo(ExportJob.SUCCEEDED);
    verify(artifactSql).markFailed(2L, 1L, "late duplicate");
    verify(jobs, never()).save(any());
  }

  @Test
  void aWorkerThatLosesTheClaimDoesNotWriteAnotherArtifact() {
    requested("CSV");
    when(jobs.claim(eq(2L), eq(1L), any())).thenReturn(0);
    service.run(1L);
    verify(approvalExpiry).expireIfDue(2L, 1L);
    verifyNoInteractions(objects);
    verify(queries, never()).runResolved(any(), anyLong(), any(), any());
  }
}
