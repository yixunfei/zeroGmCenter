package com.gmweb.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.gmweb.model.ExportJob;
import com.gmweb.model.QueryDefinition;
import com.gmweb.platform.ObjectStore;
import com.gmweb.repo.ExportJobRepository;
import com.gmweb.security.AuthorizationService;
import com.gmweb.security.TenantContext;
import com.gmweb.web.OperationConflictException;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * R4 §6: export_jobs (tenant, request_key) as the single idempotency anchor — same key + same
 * fingerprint reuses, a different fingerprint is rejected, and the key/hash land on created rows.
 */
class ExportRequestKeyIdempotencyTest {
  private final ExportJobRepository jobs = mock(ExportJobRepository.class);
  private final AuthorizationService authorization = mock(AuthorizationService.class);
  private final QueryEngineService queries = mock(QueryEngineService.class);
  private final ObjectStore store = mock(ObjectStore.class);
  private final ExportQuotaService quotas = mock(ExportQuotaService.class);
  private final FieldPolicyService fieldPolicies = mock(FieldPolicyService.class);
  private final AuditService audit = mock(AuditService.class);
  private final MetricsService metrics = mock(MetricsService.class);
  private final ExportJobService service =
      new ExportJobService(
          jobs, mock(com.gmweb.repo.ExportJobApprovalStore.class),
          mock(LegacyExportApprovalExpiryService.class), authorization, queries, store, quotas, fieldPolicies,
          mock(LegacyExportProjection.class), mock(LegacyArtifactScopeCapture.class),
          mock(LegacyExportArtifactFactory.class),
          mock(LegacyExportArtifactCompletionService.class),
          mock(com.gmweb.repo.LegacyExportArtifactSql.class), audit, metrics,
          mock(LegacyExportDownloadReadService.class));

  private final Map<String, Object> query = Map.of("page", 0, "pageSize", 1000);

  @BeforeEach
  void setup() {
    TenantContext.set(1L);
  }

  @AfterEach
  void clear() {
    TenantContext.clear();
  }

  private ExportJob existing(String requestKey, String fingerprint) {
    ExportJob job = new ExportJob();
    job.setId(9L);
    job.setTenantId(1L);
    job.setQueryKey("players");
    job.setStatus(ExportJob.PENDING);
    job.setApprovalState("NOT_REQUIRED");
    job.setRequestKey(requestKey);
    job.setRequestHash(fingerprint);
    return job;
  }

  @Test
  void sameKeyAndFingerprintReusesTheRowWithoutReexecuting() {
    String fingerprint = ExportJobService.requestFingerprint("players", query, "CSV", "h08-test");
    ExportJob stored = existing("h08-req-1", fingerprint);
    when(jobs.findByTenantIdAndRequestKey(1L, "h08-req-1")).thenReturn(Optional.of(stored));

    ExportJob result = service.request("players", query, "CSV", "h08-test", "h08-req-1");

    assertThat(result).isSameAs(stored);
    assertThat(result.getApprovalState()).isEqualTo("NOT_REQUIRED");
    verify(queries, never()).definition(any());
    verify(queries, never()).requiresExportApproval(any());
    verify(jobs, never()).save(any());
    verify(audit, never()).record(any(), any(), any(), any());
  }

  @Test
  void sameKeyWithDifferentFingerprintIsRejected() {
    ExportJob stored = existing("h08-req-2", "other-fingerprint");
    when(jobs.findByTenantIdAndRequestKey(1L, "h08-req-2")).thenReturn(Optional.of(stored));

    assertThatThrownBy(() -> service.request("players", query, "CSV", "h08-test", "h08-req-2"))
        .isInstanceOf(OperationConflictException.class);
    verify(jobs, never()).save(any());
  }

  @Test
  void createdRowCarriesTheRequestKeyAndFingerprint() {
    when(jobs.findByTenantIdAndRequestKey(1L, "h08-req-3")).thenReturn(Optional.empty());
    QueryDefinition definition = mock(QueryDefinition.class);
    when(definition.isExportAllowed()).thenReturn(true);
    when(definition.getSourceRef()).thenReturn("players");
    when(queries.definition("players")).thenReturn(definition);
    when(queries.requiresExportApproval(definition)).thenReturn(false);
    when(queries.selectedFields(definition)).thenReturn(List.of("id"));
    when(fieldPolicies.exportableFields("players", List.of("id"))).thenReturn(Set.of("id"));
    when(jobs.save(any())).thenAnswer(i -> i.getArgument(0));

    ExportJob result = service.request("players", query, "CSV", "h08-test", "h08-req-3");

    assertThat(result.getRequestKey()).isEqualTo("h08-req-3");
    assertThat(result.getRequestHash())
        .isEqualTo(ExportJobService.requestFingerprint("players", query, "CSV", "h08-test"));
    assertThat(result.getStatus()).isEqualTo(ExportJob.PENDING);
    assertThat(result.getApprovalState()).isEqualTo("NOT_REQUIRED");
  }
}
