package com.gmweb.queryexecution;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.reset;

import com.gmweb.queryexecution.ExportApprovalDecisionCommand.Verdict;
import com.gmweb.queryexecution.ExportApprovalDecisionResult.Outcome;
import com.gmweb.queryexecution.approval.ApprovalState;
import com.gmweb.queryexecution.approval.query.FactsWarning;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.security.access.AccessDeniedException;

/**
 * H2 裁决组件定向（R5 §5.3/§5.5/§10.3 正反例全量）。
 *
 * <p>不接 HTTP 路由、不接生产受理、worker 禁用；审批行以 JPA/SQL fixture 构造；
 * 截止一律用数据库时钟表达式构造，不以 Java 时钟冒充 DB now。取消相邻场景按现有
 * 取消协议真实调用 DatasetJobStore.cancel。
 */
@SpringBootTest(
    properties = {
      "spring.datasource.url=jdbc:h2:mem:approval-decision-core;MODE=MySQL;DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=10000",
      "spring.datasource.username=sa",
      "spring.datasource.password=",
      "spring.jpa.hibernate.ddl-auto=none",
      "app.platform.query.approval-approved-ttl-seconds=3600",
      "app.data-platform.worker.enabled=false"
    })
class ExportApprovalDecisionCoreTest extends AbstractExportApprovalDecisionTest {

  private static final String APPROVER_A = "approver-a";
  private static final String APPROVER_B = "approver-b";

  private void registerApprovers() {
    registerUser(APPROVER_A, "ADMIN", 1L);
    registerUser(APPROVER_B, "ADMIN", 1L);
    registerUser("owner", "ADMIN", 1L);
    registerUser("viewer", "VIEWER", 1L);
  }

  @Test
  void approveFirstDecisionWithNullPendingDeadline() {
    registerApprovers();
    long id = newPendingJob("owner", null);
    login(APPROVER_A, 1L);
    ExportApprovalDecisionResult result =
        service.decide(new ExportApprovalDecisionCommand(id, Verdict.APPROVE, FINGERPRINT));
    assertThat(result.outcome()).isEqualTo(Outcome.APPROVED);
    assertThat(result.httpSemantic()).isEqualTo(200);
    assertThat(result.status()).isEqualTo("QUEUED");
    assertThat(result.approvalState()).isEqualTo(ApprovalState.APPROVED);
    assertThat(result.approvedBy()).isEqualTo(APPROVER_A);
    assertThat(result.approvedAt()).isNotNull();
    assertThat(java.time.Duration.between(result.approvedAt(), result.approvalValidUntil()))
        .isCloseTo(Duration.ofSeconds(TTL_SECONDS), Duration.ofSeconds(2));
    DatasetJob read = row(id);
    assertThat(read.getApprovalState()).isEqualTo(ApprovalState.APPROVED);
    assertThat(read.getApprovedBy()).isEqualTo(APPROVER_A);
    assertThat(read.getPendingExpiresAt()).isNull();
    assertFrozenFactsUnchanged(read);
    assertThat(auditCount("EXPORT_APPROVAL_APPROVED", id)).isEqualTo(1);
    assertThat(jdbc.queryForObject(
            "SELECT detail FROM audit_logs WHERE action='EXPORT_APPROVAL_APPROVED' AND target=?",
            String.class, Long.toString(id)))
        .contains("fp=" + FINGERPRINT.substring(0, 12))
        .contains("rules=rules-test-v1")
        .doesNotContain(FINGERPRINT)
        .doesNotContain("{\"q\":1}");
  }

  @Test
  void approveNormalizesUppercaseHexBeforeComparing() {
    registerApprovers();
    long id = newPendingJob("owner", null);
    login(APPROVER_A, 1L);
    ExportApprovalDecisionResult result =
        service.decide(new ExportApprovalDecisionCommand(
            id, Verdict.APPROVE, FINGERPRINT.toUpperCase(java.util.Locale.ROOT)));
    assertThat(result.outcome()).isEqualTo(Outcome.APPROVED);
  }

  /**
   * H20-DECISION-CORE-NULL-VERDICT-01 反例：空方向必须在触行前以受控输入错误拒绝，
   * 不得解释为 APPROVE/REJECT，不改任务行、不写任何审批审计；有效方向不受影响。
   */
  @Test
  void nullVerdictIsControlledInputErrorWithoutRowTouch() {
    registerApprovers();
    long id = newPendingJob("owner", null);
    login(APPROVER_A, 1L);
    assertThatThrownBy(() -> service.decide(
            new ExportApprovalDecisionCommand(id, null, FINGERPRINT)))
        .isInstanceOf(IllegalArgumentException.class);
    DatasetJob read = row(id);
    assertThat(read.getStatus()).isEqualTo("QUEUED");
    assertThat(read.getApprovalState()).isEqualTo(ApprovalState.PENDING);
    assertThat(read.getApprovedBy()).isNull();
    assertThat(read.getApprovedAt()).isNull();
    assertThat(read.getFinishedAt()).isNull();
    assertThat(read.getFailure()).isNull();
    assertThat(auditCount("EXPORT_APPROVAL_APPROVED", id)).isZero();
    assertThat(auditCount("EXPORT_APPROVAL_REJECTED", id)).isZero();
    assertThat(decisionAuditTotal()).isZero();
    assertThat(service.decide(new ExportApprovalDecisionCommand(id, Verdict.APPROVE, FINGERPRINT)).outcome())
        .isEqualTo(Outcome.APPROVED);
    assertThat(auditCount("EXPORT_APPROVAL_APPROVED", id)).isEqualTo(1);
  }

  @Test
  void approveFuturePendingDeadlineSucceeds() {
    registerApprovers();
    long id = newPendingJob("owner", null);
    setPendingDeadlineByDbClock(id, 60);
    login(APPROVER_A, 1L);
    assertThat(service.decide(new ExportApprovalDecisionCommand(id, Verdict.APPROVE, FINGERPRINT)).outcome())
        .isEqualTo(Outcome.APPROVED);
    assertThat(row(id).getPendingExpiresAt()).isNull();
  }

  @Test
  void pendingDeadlineAtOrBeforeDbNowRefusesWithoutWrite() {
    registerApprovers();
    long equalId = newPendingJob("owner", null);
    setPendingDeadlineByDbClock(equalId, 0);
    long pastId = newPendingJob("owner", null);
    setPendingDeadlineByDbClock(pastId, -60);
    login(APPROVER_A, 1L);
    for (long id : new long[] {equalId, pastId}) {
      ExportApprovalDecisionResult result =
          service.decide(new ExportApprovalDecisionCommand(id, Verdict.APPROVE, FINGERPRINT));
      assertThat(result.outcome()).isEqualTo(Outcome.PENDING_EXPIRED);
      assertThat(result.httpSemantic()).isEqualTo(409);
      DatasetJob read = row(id);
      assertThat(read.getStatus()).isEqualTo("QUEUED");
      assertThat(read.getApprovalState()).isEqualTo(ApprovalState.PENDING);
      assertThat(read.getPendingExpiresAt()).isNotNull();
      assertThat(read.getApprovedBy()).isNull();
      assertThat(auditCount("EXPORT_APPROVAL_APPROVED", id)).isZero();
    }
  }

  @Test
  void rejectFirstDecisionReachesTerminalWithLeaseAndPendingCleared() {
    registerApprovers();
    long id = newPendingJob("owner", null);
    setLeaseByDbClock(id);
    login(APPROVER_A, 1L);
    ExportApprovalDecisionResult result =
        service.decide(new ExportApprovalDecisionCommand(id, Verdict.REJECT, FINGERPRINT));
    assertThat(result.outcome()).isEqualTo(Outcome.REJECTED);
    assertThat(result.httpSemantic()).isEqualTo(200);
    assertThat(result.status()).isEqualTo("FAILED");
    assertThat(result.approvalState()).isEqualTo(ApprovalState.REJECTED);
    assertThat(result.approvedBy()).isEqualTo(APPROVER_A);
    assertThat(result.approvedAt()).isNotNull();
    assertThat(result.approvalValidUntil()).isNull();
    DatasetJob read = row(id);
    assertThat(read.getStatus()).isEqualTo("FAILED");
    assertThat(read.getFailure()).isEqualTo("审批已拒绝");
    assertThat(read.getFinishedAt()).isNotNull();
    assertThat(read.getLeaseToken()).isNull();
    assertThat(read.getLeaseUntil()).isNull();
    assertThat(read.getPendingExpiresAt()).isNull();
    assertThat(read.getApprovalValidUntil()).isNull();
    assertFrozenFactsUnchanged(read);
    assertThat(auditCount("EXPORT_APPROVAL_REJECTED", id)).isEqualTo(1);
  }

  @Test
  void selfApprovalForbiddenWithoutWrite() {
    registerApprovers();
    long id = newPendingJob("owner", null);
    login("owner", 1L);
    ExportApprovalDecisionResult result =
        service.decide(new ExportApprovalDecisionCommand(id, Verdict.APPROVE, FINGERPRINT));
    assertThat(result.outcome()).isEqualTo(Outcome.SELF_APPROVAL_FORBIDDEN);
    assertThat(result.httpSemantic()).isEqualTo(403);
    DatasetJob read = row(id);
    assertThat(read.getApprovalState()).isEqualTo(ApprovalState.PENDING);
    assertThat(read.getApprovedBy()).isNull();
    assertThat(decisionAuditTotal()).isZero();
  }

  @Test
  void crossTenantHiddenAsNotFound() {
    registerApprovers();
    long tenant2 = secondTenant();
    registerUser("approver-t2", "ADMIN", tenant2);
    long id = newPendingJob("owner", null);
    login("approver-t2", tenant2);
    ExportApprovalDecisionResult result =
        service.decide(new ExportApprovalDecisionCommand(id, Verdict.APPROVE, FINGERPRINT));
    assertThat(result.outcome()).isEqualTo(Outcome.NOT_FOUND);
    assertThat(result.httpSemantic()).isEqualTo(404);
    assertThat(row(id).getApprovalState()).isEqualTo(ApprovalState.PENDING);
    assertThat(decisionAuditTotal()).isZero();
  }

  @Test
  void missingPermissionDeniedBeforeRowTouch() {
    registerApprovers();
    long id = newPendingJob("owner", null);
    login("viewer", 1L);
    assertThatThrownBy(() -> service.decide(new ExportApprovalDecisionCommand(id, Verdict.APPROVE, FINGERPRINT)))
        .isInstanceOf(AccessDeniedException.class);
    assertThat(row(id).getApprovalState()).isEqualTo(ApprovalState.PENDING);
    assertThat(decisionAuditTotal()).isZero();
  }

  @Test
  void malformedFingerprintRejectedBeforeRowTouch() {
    registerApprovers();
    long id = newPendingJob("owner", null);
    login(APPROVER_A, 1L);
    for (String bad : new String[] {null, "0".repeat(63), "g".repeat(64), "  " + FINGERPRINT.substring(2)}) {
      assertThatThrownBy(() -> service.decide(new ExportApprovalDecisionCommand(id, Verdict.APPROVE, bad)))
          .isInstanceOf(IllegalArgumentException.class);
    }
    DatasetJob read = row(id);
    assertThat(read.getApprovalState()).isEqualTo(ApprovalState.PENDING);
    assertThat(read.getApprovalFingerprint()).isEqualTo(FINGERPRINT);
    assertThat(decisionAuditTotal()).isZero();
  }

  @Test
  void wrongFingerprintConflictsEvenForSameDirectionTerminal() {
    registerApprovers();
    long id = newPendingJob("owner", null);
    login(APPROVER_A, 1L);
    service.decide(new ExportApprovalDecisionCommand(id, Verdict.APPROVE, FINGERPRINT));
    login(APPROVER_B, 1L);
    ExportApprovalDecisionResult result =
        service.decide(new ExportApprovalDecisionCommand(id, Verdict.APPROVE, OTHER_FINGERPRINT));
    assertThat(result.outcome()).isEqualTo(Outcome.FINGERPRINT_MISMATCH);
    assertThat(result.httpSemantic()).isEqualTo(409);
    assertThat(row(id).getApprovedBy()).isEqualTo(APPROVER_A);
    assertThat(auditCount("EXPORT_APPROVAL_APPROVED", id)).isEqualTo(1);
  }

  @Test
  void oppositeVerdictConflictsKeepingFirstFacts() {
    registerApprovers();
    long id = newPendingJob("owner", null);
    login(APPROVER_A, 1L);
    service.decide(new ExportApprovalDecisionCommand(id, Verdict.APPROVE, FINGERPRINT));
    login(APPROVER_B, 1L);
    ExportApprovalDecisionResult result =
        service.decide(new ExportApprovalDecisionCommand(id, Verdict.REJECT, FINGERPRINT));
    assertThat(result.outcome()).isEqualTo(Outcome.OPPOSITE_DECISION);
    assertThat(result.httpSemantic()).isEqualTo(409);
    DatasetJob read = row(id);
    assertThat(read.getApprovalState()).isEqualTo(ApprovalState.APPROVED);
    assertThat(read.getApprovedBy()).isEqualTo(APPROVER_A);
    assertThat(read.getStatus()).isEqualTo("QUEUED");
    assertThat(decisionAuditTotal()).isEqualTo(1);
  }

  @Test
  void sameDirectionRetryByIdempotent200AcrossExecutionStatuses() {
    registerApprovers();
    long id = newPendingJob("owner", null);
    login(APPROVER_A, 1L);
    Instant firstApprovedAt =
        service.decide(new ExportApprovalDecisionCommand(id, Verdict.APPROVE, FINGERPRINT)).approvedAt();
    for (String status : new String[] {"QUEUED", "RUNNING", "SUCCEEDED", "CANCELLED"}) {
      jdbc.update("UPDATE dataset_execution_jobs SET status=? WHERE id=?", status, id);
      login(APPROVER_B, 1L);
      ExportApprovalDecisionResult result =
          service.decide(new ExportApprovalDecisionCommand(id, Verdict.APPROVE, FINGERPRINT));
      assertThat(result.outcome()).isEqualTo(Outcome.ALREADY_DECIDED);
      assertThat(result.httpSemantic()).isEqualTo(200);
      assertThat(result.approvedBy()).isEqualTo(APPROVER_A);
      assertThat(result.approvedAt()).isEqualTo(firstApprovedAt);
    }
    assertThat(row(id).getApprovedBy()).isEqualTo(APPROVER_A);
    assertThat(auditCount("EXPORT_APPROVAL_APPROVED", id)).isEqualTo(1);
  }

  @Test
  void lateFirstDecisionOnNonQueuedConflicts() {
    registerApprovers();
    long id = newPendingJob("owner", null);
    jdbc.update("UPDATE dataset_execution_jobs SET status='RUNNING' WHERE id=?", id);
    login(APPROVER_A, 1L);
    ExportApprovalDecisionResult result =
        service.decide(new ExportApprovalDecisionCommand(id, Verdict.APPROVE, FINGERPRINT));
    assertThat(result.outcome()).isEqualTo(Outcome.NOT_QUEUED);
    assertThat(result.httpSemantic()).isEqualTo(409);
    DatasetJob read = row(id);
    assertThat(read.getApprovalState()).isEqualTo(ApprovalState.PENDING);
    assertThat(read.getStatus()).isEqualTo("RUNNING");
    assertThat(decisionAuditTotal()).isZero();
  }

  @Test
  void cancelledPendingRowRefusesFirstDecision() {
    registerApprovers();
    long id = newPendingJob("owner", null);
    login("owner", 1L);
    store.cancel(id, 1L, "owner");
    assertThat(row(id).getStatus()).isEqualTo("CANCELLED");
    login(APPROVER_A, 1L);
    for (Verdict verdict : List.of(Verdict.APPROVE, Verdict.REJECT)) {
      ExportApprovalDecisionResult result =
          service.decide(new ExportApprovalDecisionCommand(id, verdict, FINGERPRINT));
      assertThat(result.outcome()).isEqualTo(Outcome.NOT_QUEUED);
    }
    assertThat(row(id).getApprovalState()).isEqualTo(ApprovalState.PENDING);
    assertThat(row(id).getApprovedBy()).isNull();
    assertThat(decisionAuditTotal()).isZero();
  }

  @Test
  void decisionFirstThenCancelKeepsApprovalAndRetrySucceeds() {
    registerApprovers();
    long id = newPendingJob("owner", null);
    login(APPROVER_A, 1L);
    service.decide(new ExportApprovalDecisionCommand(id, Verdict.APPROVE, FINGERPRINT));
    login("owner", 1L);
    store.cancel(id, 1L, "owner");
    DatasetJob cancelled = row(id);
    assertThat(cancelled.getStatus()).isEqualTo("CANCELLED");
    assertThat(cancelled.getApprovalState()).isEqualTo(ApprovalState.APPROVED);
    login(APPROVER_B, 1L);
    ExportApprovalDecisionResult retry =
        service.decide(new ExportApprovalDecisionCommand(id, Verdict.APPROVE, FINGERPRINT));
    assertThat(retry.outcome()).isEqualTo(Outcome.ALREADY_DECIDED);
    assertThat(retry.approvedBy()).isEqualTo(APPROVER_A);
    assertThat(auditCount("EXPORT_APPROVAL_APPROVED", id)).isEqualTo(1);
  }

  @Test
  void rejectedJobCancelIsNoOpAndRejectRetryIsIdempotent() {
    registerApprovers();
    long id = newPendingJob("owner", null);
    login(APPROVER_A, 1L);
    service.decide(new ExportApprovalDecisionCommand(id, Verdict.REJECT, FINGERPRINT));
    login("owner", 1L);
    store.cancel(id, 1L, "owner");
    assertThat(row(id).getStatus()).isEqualTo("FAILED");
    login(APPROVER_B, 1L);
    ExportApprovalDecisionResult retry =
        service.decide(new ExportApprovalDecisionCommand(id, Verdict.REJECT, FINGERPRINT));
    assertThat(retry.outcome()).isEqualTo(Outcome.ALREADY_DECIDED);
    assertThat(retry.approvedBy()).isEqualTo(APPROVER_A);
    assertThat(auditCount("EXPORT_APPROVAL_REJECTED", id)).isEqualTo(1);
  }

  @Test
  void concurrentSameDirectionHasSingleWinnerAndUniqueAudit() throws Exception {
    registerApprovers();
    long id = newPendingJob("owner", null);
    List<ExportApprovalDecisionResult> results =
        decideConcurrently(List.of(APPROVER_A, APPROVER_B), List.of(Verdict.APPROVE, Verdict.APPROVE), id);
    assertThat(results).extracting(ExportApprovalDecisionResult::outcome)
        .containsExactlyInAnyOrder(Outcome.APPROVED, Outcome.ALREADY_DECIDED);
    DatasetJob read = row(id);
    assertThat(read.getApprovalState()).isEqualTo(ApprovalState.APPROVED);
    assertThat(read.getApprovedBy()).isIn(APPROVER_A, APPROVER_B);
    assertThat(auditCount("EXPORT_APPROVAL_APPROVED", id)).isEqualTo(1);
    assertThat(read.getApprovedAt()).isNotNull();
  }

  @Test
  void concurrentOppositeVerdictsYieldExactlyOneWinner() throws Exception {
    registerApprovers();
    long id = newPendingJob("owner", null);
    List<ExportApprovalDecisionResult> results =
        decideConcurrently(List.of(APPROVER_A, APPROVER_B), List.of(Verdict.APPROVE, Verdict.REJECT), id);
    List<Outcome> outcomes = results.stream().map(ExportApprovalDecisionResult::outcome).toList();
    assertThat(outcomes).hasSize(2).contains(Outcome.OPPOSITE_DECISION);
    assertThat(outcomes).containsAnyOf(Outcome.APPROVED, Outcome.REJECTED);
    DatasetJob read = row(id);
    if (outcomes.contains(Outcome.REJECTED)) {
      assertThat(read.getApprovalState()).isEqualTo(ApprovalState.REJECTED);
      assertThat(read.getStatus()).isEqualTo("FAILED");
      assertThat(auditCount("EXPORT_APPROVAL_REJECTED", id)).isEqualTo(1);
    } else {
      assertThat(read.getApprovalState()).isEqualTo(ApprovalState.APPROVED);
      assertThat(read.getStatus()).isEqualTo("QUEUED");
      assertThat(auditCount("EXPORT_APPROVAL_APPROVED", id)).isEqualTo(1);
    }
    assertThat(decisionAuditTotal()).isEqualTo(1);
  }

  @Test
  void auditFailureRollsBackCasAndRetrySucceeds() {
    registerApprovers();
    long id = newPendingJob("owner", null);
    doThrow(new RuntimeException("audit-down"))
        .when(audit).record(eq(APPROVER_A), eq("EXPORT_APPROVAL_APPROVED"), anyString(), anyString());
    login(APPROVER_A, 1L);
    assertThatThrownBy(() -> service.decide(new ExportApprovalDecisionCommand(id, Verdict.APPROVE, FINGERPRINT)))
        .isInstanceOf(RuntimeException.class)
        .hasMessageContaining("audit-down");
    DatasetJob rolled = row(id);
    assertThat(rolled.getApprovalState()).isEqualTo(ApprovalState.PENDING);
    assertThat(rolled.getApprovedBy()).isNull();
    assertThat(decisionAuditTotal()).isZero();
    reset(audit);
    ExportApprovalDecisionResult retry =
        service.decide(new ExportApprovalDecisionCommand(id, Verdict.APPROVE, FINGERPRINT));
    assertThat(retry.outcome()).isEqualTo(Outcome.APPROVED);
    assertThat(auditCount("EXPORT_APPROVAL_APPROVED", id)).isEqualTo(1);
  }

  @Test
  void illegalApprovalAxisSurfacesControlledImplementationError() {
    registerApprovers();
    long id = newPendingJob("owner", null);
    jdbc.update("UPDATE dataset_execution_jobs SET approval_state='NOT_REQUIRED' WHERE id=?", id);
    login(APPROVER_A, 1L);
    assertThatThrownBy(() -> service.decide(new ExportApprovalDecisionCommand(id, Verdict.APPROVE, FINGERPRINT)))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("approval-decision-illegal-axis");
    assertThat(decisionAuditTotal()).isZero();
  }

  @Test
  void approvedTtlWindowTruncatesToDbMicroseconds() {
    registerApprovers();
    long id = newPendingJob("owner", null);
    login(APPROVER_A, 1L);
    ExportApprovalDecisionResult result =
        service.decide(new ExportApprovalDecisionCommand(id, Verdict.APPROVE, FINGERPRINT));
    DatasetJob read = row(id);
    assertThat(read.getApprovalValidUntil().truncatedTo(ChronoUnit.MICROS))
        .isEqualTo(read.getApprovalValidUntil());
    assertThat(Duration.between(read.getApprovedAt(), read.getApprovalValidUntil()).toSeconds())
        .isBetween(TTL_SECONDS - 2, TTL_SECONDS + 2);
  }

  @Test
  void successProjectionIsSharedBetweenFirstDecisionAndRetry() {
    registerApprovers();
    long id = newPendingJob("owner", null);
    login(APPROVER_A, 1L);
    ExportApprovalDecisionResult first =
        service.decide(new ExportApprovalDecisionCommand(id, Verdict.APPROVE, FINGERPRINT));
    login(APPROVER_B, 1L);
    ExportApprovalDecisionResult retry =
        service.decide(new ExportApprovalDecisionCommand(id, Verdict.APPROVE, FINGERPRINT));

    assertThat(first.outcome()).isEqualTo(Outcome.APPROVED);
    assertThat(retry.outcome()).isEqualTo(Outcome.ALREADY_DECIDED);
    assertThat(first.firstDecision()).isTrue();
    assertThat(retry.firstDecision()).isFalse();
    assertThat(first.approvalFingerprint()).isEqualTo(FINGERPRINT);
    assertThat(retry.approvalFingerprint()).isEqualTo(first.approvalFingerprint());
    assertThat(retry.approvalRulesVersion()).isEqualTo(first.approvalRulesVersion());
    assertThat(retry.format()).isEqualTo(first.format());
    assertThat(retry.allowedMaxRows()).isEqualTo(first.allowedMaxRows());
    assertThat(retry.allowedMaxBytes()).isEqualTo(first.allowedMaxBytes());
    assertThat(retry.facts()).isEqualTo(first.facts());
    assertThat(retry.approvedBy()).isEqualTo(APPROVER_A);
    assertThat(retry.approvedAt()).isEqualTo(first.approvedAt());
    assertThat(retry.approvalValidUntil()).isEqualTo(first.approvalValidUntil());
    assertThat(first.facts().complete()).isTrue();
    assertThat(first.facts().warnings()).isEmpty();
    assertThat(auditCount("EXPORT_APPROVAL_APPROVED", id)).isEqualTo(1);
  }

  @Test
  void failureOutcomesCarryNoNewProjection() {
    registerApprovers();
    long id = newPendingJob("owner", null);
    login(APPROVER_B, 1L);
    ExportApprovalDecisionResult mismatch =
        service.decide(new ExportApprovalDecisionCommand(id, Verdict.APPROVE, OTHER_FINGERPRINT));
    assertThat(mismatch.outcome()).isEqualTo(Outcome.FINGERPRINT_MISMATCH);
    assertNoProjection(mismatch);

    ExportApprovalDecisionResult notFound =
        service.decide(new ExportApprovalDecisionCommand(999_999L, Verdict.APPROVE, FINGERPRINT));
    assertThat(notFound.outcome()).isEqualTo(Outcome.NOT_FOUND);
    assertNoProjection(notFound);

    login(APPROVER_A, 1L);
    service.decide(new ExportApprovalDecisionCommand(id, Verdict.APPROVE, FINGERPRINT));
    login(APPROVER_B, 1L);
    ExportApprovalDecisionResult opposite =
        service.decide(new ExportApprovalDecisionCommand(id, Verdict.REJECT, FINGERPRINT));
    assertThat(opposite.outcome()).isEqualTo(Outcome.OPPOSITE_DECISION);
    assertNoProjection(opposite);

    long self = newPendingJob("owner", null);
    login("owner", 1L);
    ExportApprovalDecisionResult selfResult =
        service.decide(new ExportApprovalDecisionCommand(self, Verdict.APPROVE, FINGERPRINT));
    assertThat(selfResult.outcome()).isEqualTo(Outcome.SELF_APPROVAL_FORBIDDEN);
    assertNoProjection(selfResult);

    long notQueued = newPendingJob("owner", null);
    jdbc.update("UPDATE dataset_execution_jobs SET status='CANCELLED' WHERE id=?", notQueued);
    login(APPROVER_A, 1L);
    ExportApprovalDecisionResult notQueuedResult =
        service.decide(new ExportApprovalDecisionCommand(notQueued, Verdict.APPROVE, FINGERPRINT));
    assertThat(notQueuedResult.outcome()).isEqualTo(Outcome.NOT_QUEUED);
    assertNoProjection(notQueuedResult);

    long expired = newPendingJob("owner", null);
    jdbc.update(
        "UPDATE dataset_execution_jobs"
            + " SET pending_expires_at=DATEADD('SECOND', -60, CURRENT_TIMESTAMP) WHERE id=?",
        expired);
    ExportApprovalDecisionResult expiredResult =
        service.decide(new ExportApprovalDecisionCommand(expired, Verdict.APPROVE, FINGERPRINT));
    assertThat(expiredResult.outcome()).isEqualTo(Outcome.PENDING_EXPIRED);
    assertNoProjection(expiredResult);

    assertThat(auditCount("EXPORT_APPROVAL_APPROVED", id)).isEqualTo(1);
    assertThat(auditCount("EXPORT_APPROVAL_REJECTED", id)).isZero();
    assertThat(decisionAuditTotal()).isEqualTo(1);
  }

  @Test
  void factsCompletenessReflectsOnlyMissingColumns() {
    registerApprovers();
    long missingRules = newPendingJob("owner", null);
    jdbc.update(
        "UPDATE dataset_execution_jobs SET approval_rules_version=NULL WHERE id=?", missingRules);
    long missingBudgets = newPendingJob("owner", null);
    jdbc.update(
        "UPDATE dataset_execution_jobs SET allowed_max_rows=NULL, allowed_max_bytes=NULL"
            + " WHERE id=?",
        missingBudgets);
    long missingFormat = newPendingJob("owner", null);
    jdbc.update("UPDATE dataset_execution_jobs SET format=NULL WHERE id=?", missingFormat);
    long oldRules = newPendingJob("owner", null);
    jdbc.update(
        "UPDATE dataset_execution_jobs SET approval_rules_version='rules-old-v0' WHERE id=?",
        oldRules);

    login(APPROVER_A, 1L);
    ExportApprovalDecisionResult rules =
        service.decide(
            new ExportApprovalDecisionCommand(missingRules, Verdict.APPROVE, FINGERPRINT));
    assertThat(rules.facts().complete()).isFalse();
    assertThat(rules.facts().warnings())
        .containsExactly(FactsWarning.RULES_VERSION_MISSING);

    ExportApprovalDecisionResult budgets =
        service.decide(
            new ExportApprovalDecisionCommand(missingBudgets, Verdict.APPROVE, FINGERPRINT));
    assertThat(budgets.facts().complete()).isFalse();
    assertThat(budgets.facts().warnings()).containsExactly(FactsWarning.BUDGET_MISSING);

    ExportApprovalDecisionResult format =
        service.decide(
            new ExportApprovalDecisionCommand(missingFormat, Verdict.APPROVE, FINGERPRINT));
    assertThat(format.facts().complete()).isFalse();
    assertThat(format.facts().warnings()).containsExactly(FactsWarning.FORMAT_MISSING);

    ExportApprovalDecisionResult historicalRules =
        service.decide(new ExportApprovalDecisionCommand(oldRules, Verdict.APPROVE, FINGERPRINT));
    assertThat(historicalRules.facts().complete()).isTrue();
    assertThat(historicalRules.facts().warnings()).isEmpty();
  }

  private static void assertNoProjection(ExportApprovalDecisionResult result) {
    assertThat(result.approvalFingerprint()).isNull();
    assertThat(result.approvalRulesVersion()).isNull();
    assertThat(result.format()).isNull();
    assertThat(result.allowedMaxRows()).isNull();
    assertThat(result.allowedMaxBytes()).isNull();
    assertThat(result.facts()).isNull();
  }
}
