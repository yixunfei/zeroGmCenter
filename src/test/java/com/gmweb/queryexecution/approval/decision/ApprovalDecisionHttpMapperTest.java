package com.gmweb.queryexecution.approval.decision;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.gmweb.queryexecution.ExportApprovalDecisionResult;
import com.gmweb.queryexecution.ExportApprovalDecisionUnavailableException;
import com.gmweb.queryexecution.approval.ApprovalState;
import com.gmweb.queryexecution.approval.ExportFormat;
import com.gmweb.queryexecution.approval.query.FactsCompleteness;
import com.gmweb.web.ApiResponse;
import java.time.Instant;
import java.util.Locale;
import org.junit.jupiter.api.Test;
import org.springframework.http.ResponseEntity;

/**
 * 裁决 HTTP 边界的纯单元证明：200 指纹不变量 fail-closed，异常 advice 不泄露内部措辞。
 *
 * <p>完整 HTTP 路由行为在 {@link ApprovalDecisionHttpMockMvcTest}；本类只覆盖难以用真实
 * 数据库制造的成功行不变量与 advice 文案闭合。
 */
class ApprovalDecisionHttpMapperTest {

  private static final String FINGERPRINT = "0123456789abcdef".repeat(4);

  @Test
  void uppercaseRowFingerprintFailsClosedInsteadOfEchoingRequest() {
    ExportApprovalDecisionResult result =
        new ExportApprovalDecisionResult(
            ExportApprovalDecisionResult.Outcome.APPROVED,
            "QUEUED",
            ApprovalState.APPROVED,
            "approver-a",
            Instant.parse("2026-10-20T00:00:00Z"),
            Instant.parse("2026-10-20T01:00:00Z"),
            FINGERPRINT.toUpperCase(Locale.ROOT),
            "rules-v1",
            "CSV",
            5000L,
            4_000_000L,
            FactsCompleteness.of(
                FINGERPRINT.toUpperCase(Locale.ROOT),
                "rules-v1",
                ExportFormat.CSV,
                5000L,
                4_000_000L));

    assertThatThrownBy(() -> ApprovalDecisionHttpMapper.response(7L, result))
        .isInstanceOf(ApprovalDecisionInvariantException.class)
        .hasMessage("审批裁决结果不满足服务端不变量");
  }

  @Test
  void invariantAdviceReturnsFixed500WithoutKernelMessage() {
    ResponseEntity<ApiResponse<Void>> response =
        new ApprovalDecisionExceptionHandler().invariant(new ApprovalDecisionInvariantException());

    assertThat(response.getStatusCode().value()).isEqualTo(500);
    assertThat(response.getBody()).isNotNull();
    assertThat(response.getBody().success()).isFalse();
    assertThat(response.getBody().data()).isNull();
    assertThat(response.getBody().error().code()).isEqualTo("APPROVAL_INVARIANT");
    assertThat(response.getBody().error().details()).isEqualTo("审批裁决状态不满足服务端不变量");
    assertThat(response.getBody().error().retryable()).isFalse();
  }

  @Test
  void genericIllegalStateIsGeneric500NotInvariant() {
    ResponseEntity<ApiResponse<Void>> response =
        new ApprovalDecisionExceptionHandler()
            .unexpectedState(new IllegalStateException("db down at secret-host"));

    assertThat(response.getStatusCode().value()).isEqualTo(500);
    assertThat(response.getBody()).isNotNull();
    assertThat(response.getBody().data()).isNull();
    assertThat(response.getBody().error().code()).isEqualTo("INTERNAL_ERROR");
    assertThat(response.getBody().error().details()).isEqualTo("Internal server error");
    assertThat(response.getBody().error().details()).doesNotContain("db down", "secret-host");
  }

  @Test
  void unavailableAdviceReturnsFixed503WithoutPropertyOrReasonLeak() {
    ResponseEntity<ApiResponse<Void>> response =
        new ApprovalDecisionExceptionHandler()
            .unavailable(
                new ExportApprovalDecisionUnavailableException(
                    "P-3 批准TTL必须为正值，裁决入口禁用 raw=-1"));

    assertThat(response.getStatusCode().value()).isEqualTo(503);
    assertThat(response.getBody()).isNotNull();
    assertThat(response.getBody().data()).isNull();
    assertThat(response.getBody().error().code()).isEqualTo("APPROVAL_DECISION_UNAVAILABLE");
    assertThat(response.getBody().error().details()).isEqualTo("审批裁决当前不可用");
    assertThat(response.getBody().error().details()).doesNotContain("P-3", "TTL", "-1");
    assertThat(response.getBody().error().retryable()).isFalse();
  }
}
