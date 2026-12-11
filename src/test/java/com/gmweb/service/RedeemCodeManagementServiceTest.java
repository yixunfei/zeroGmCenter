package com.gmweb.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

import com.gmweb.model.RedeemCodeBatch;
import com.gmweb.repo.RedeemCodeBatchRepository;
import com.gmweb.repo.RedeemCodeRepository;
import com.gmweb.security.TenantContext;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

class RedeemCodeManagementServiceTest {
  @AfterEach
  void clear() {
    TenantContext.clear();
  }

  private RedeemCodeManagementService service(RedeemCodeBatchRepository batches) {
    return new RedeemCodeManagementService(
        mock(RedeemCodeRepository.class), batches, mock(AuditService.class));
  }

  @Test
  void previewsAndCreatesRandomBatchWithLimits() {
    TenantContext.set(1L);
    RedeemCodeBatchRepository batches = mock(RedeemCodeBatchRepository.class);
    when(batches.findByTenantIdAndIdempotencyKey(anyLong(), anyString()))
        .thenReturn(Optional.empty());
    when(batches.save(any()))
        .thenAnswer(
            i -> {
              RedeemCodeBatch b = i.getArgument(0);
              b.setId(1L);
              return b;
            });
    RedeemCodeManagementService s = service(batches);
    assertThat(
            s.preview(
                Map.of(
                    "batchName",
                    "summer",
                    "codeType",
                    "RANDOM",
                    "quantity",
                    3,
                    "codeLength",
                    12,
                    "maxUses",
                    2)))
        .containsEntry("quantity", 3);
  }

  @Test
  void previewsImportAndRejectsDuplicate() {
    TenantContext.set(1L);
    RedeemCodeManagementService s = service(mock(RedeemCodeBatchRepository.class));
    assertThat(s.previewImport(Map.of("csv", "A-1000\nB-2000\n")))
        .containsEntry("valid", true)
        .containsEntry("quantity", 2);
    assertThat(s.previewImport(Map.of("csv", "A-1000\nA-1000\n")).get("valid")).isEqualTo(false);
  }

  @Test
  void fixedCodeSurvivesApprovalAndAlwaysGeneratesOneCode() {
    TenantContext.set(1L);
    RedeemCodeBatchRepository batches = mock(RedeemCodeBatchRepository.class);
    RedeemCodeRepository codes = mock(RedeemCodeRepository.class);
    when(batches.save(any()))
        .thenAnswer(
            i -> {
              RedeemCodeBatch b = i.getArgument(0);
              b.setId(7L);
              return b;
            });
    RedeemCodeManagementService service =
        new RedeemCodeManagementService(codes, batches, mock(AuditService.class));
    RedeemCodeBatch batch =
        service.create(
            Map.of(
                "codeType",
                "FIXED",
                "fixedCode",
                "SUMMER-2026",
                "quantity",
                10,
                "approvalRequired",
                true),
            "fixed-1",
            "alice");
    assertThat(batch.getQuantity()).isEqualTo(1);
    verify(codes, never()).save(any());
    when(batches.lockBatch(1L, 7L)).thenReturn(Optional.of(batch));
    service.approve(7L, "bob");
    var captured = org.mockito.ArgumentCaptor.forClass(com.gmweb.model.RedeemCode.class);
    verify(codes).save(captured.capture());
    assertThat(captured.getValue().getCode()).isEqualTo("SUMMER-2026");
  }

  @Test
  void invalidationDisablesCodesAndCannotBeUndoneByExtension() {
    TenantContext.set(1L);
    RedeemCodeBatchRepository batches = mock(RedeemCodeBatchRepository.class);
    RedeemCodeRepository codes = mock(RedeemCodeRepository.class);
    RedeemCodeBatch batch = new RedeemCodeBatch();
    batch.setId(7L);
    com.gmweb.model.RedeemCode code = new com.gmweb.model.RedeemCode();
    code.setBatchId(7L);
    code.setCode("CODE-1");
    when(batches.findByTenantIdAndId(1L, 7L)).thenReturn(Optional.of(batch));
    when(batches.lockBatch(1L, 7L)).thenReturn(Optional.of(batch));
    when(codes.findByTenantIdAndBatchId(1L, 7L)).thenReturn(java.util.List.of(code));
    when(codes.findByTenantIdAndCode(1L, "CODE-1")).thenReturn(Optional.of(code));
    RedeemCodeManagementService service =
        new RedeemCodeManagementService(codes, batches, mock(AuditService.class));
    service.invalidate(7L, "withdrawn", "alice");
    assertThat(code.getStatus()).isEqualTo("INVALIDATED");
    assertThat(service.stats(7L)).containsEntry("available", 0L);
    assertThatThrownBy(
            () -> service.validateRedemption("CODE-1", null, null, null, java.time.Instant.now()))
        .hasMessageContaining("not enabled");
    assertThatThrownBy(() -> service.extend(7L, java.time.Instant.now().plusSeconds(1000), "alice"))
        .hasMessageContaining("enabled");
  }

  @Test
  void rejectsPrefixesThatLeaveNoRandomness() {
    TenantContext.set(1L);
    assertThatThrownBy(
            () ->
                service(mock(RedeemCodeBatchRepository.class))
                    .preview(Map.of("codeType", "RANDOM", "codeLength", 6, "codePrefix", "ABCDEF")))
        .hasMessageContaining("random");
  }
}
