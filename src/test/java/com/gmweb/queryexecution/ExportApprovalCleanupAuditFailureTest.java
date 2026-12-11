package com.gmweb.queryexecution;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

import com.gmweb.queryexecution.approval.ApprovalState;
import com.gmweb.service.AuditService;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.mock.mockito.MockBean;

/**
 * 疑问：审计故障是否整行回滚且不阻止后续行？201 行失效在 200/轮 + 轮转游标下是否前进、
 * 失败前缀是否饿死尾部？最小用例：A5/A6 单行审计抛错→状态与审计同回滚、同轮后续行成功、
 * 下一轮可重试；201 行分支②多轮清扫后全部 FAILED 且审计目标 201 个不重复。证据类型：
 * 受控 MockBean 审计故障 + 真实 H2 事务（latch 不需要：故障为同步注入，不用长 sleep/
 * 压力模拟）。
 */
class ExportApprovalCleanupAuditFailureTest extends AbstractExportApprovalClaimCleanupTest {
  @MockBean AuditService audit;
  @Autowired ExportApprovalPendingTimeoutService pendingTimeouts;
  @Autowired ExportApprovalStaleCleanupService staleCleanups;

  @Test void a5AuditFailureRollsBackRowDoesNotBlockOthersAndRetriesNextRound() {
    long first = pendingJob(Instant.now().minusSeconds(5));
    long second = pendingJob(Instant.now().minusSeconds(5));
    doThrow(new RuntimeException("audit down"))
        .doReturn(null)
        .when(audit)
        .record(
            eq("export-approval-timeout"),
            eq(ExportApprovalPendingTimeoutService.ACTION),
            eq(Long.toString(first)),
            anyString());
    assertThat(pendingTimeouts.sweep()).isEqualTo(1); // 首行回滚被隔离，次行成功
    assertThat(row(first).get("status")).isEqualTo("QUEUED"); // 状态+审计整体回滚
    assertThat(row(first).get("finished_at")).isNull();
    assertThat(row(second).get("status")).isEqualTo("CANCELLED");
    assertThat(pendingTimeouts.sweep()).isEqualTo(1); // 下一轮重试成功
    assertThat(row(first).get("status")).isEqualTo("CANCELLED");
    verify(audit, times(2))
        .record(
            eq("export-approval-timeout"),
            eq(ExportApprovalPendingTimeoutService.ACTION),
            eq(Long.toString(first)),
            anyString());
  }

  @Test void a6AuditFailureRollsBackRowDoesNotBlockOthersAndRetriesNextRound() {
    long first = staleRow();
    long second = staleRow();
    doThrow(new RuntimeException("audit down"))
        .doReturn(null)
        .when(audit)
        .record(
            eq("export-approval-cleanup"),
            eq(ExportApprovalStaleCleanupService.ACTION_EXPIRED),
            eq(Long.toString(first)),
            anyString());
    assertThat(staleCleanups.sweep()).isEqualTo(1); // 首行回滚被隔离，次行成功
    assertThat(row(first).get("status")).isEqualTo("QUEUED");
    assertThat(row(second).get("status")).isEqualTo("FAILED");
    assertThat(staleCleanups.sweep()).isEqualTo(1); // 下一轮重试成功
    assertThat(row(first).get("status")).isEqualTo("FAILED");
    verify(audit, times(2))
        .record(
            eq("export-approval-cleanup"),
            eq(ExportApprovalStaleCleanupService.ACTION_EXPIRED),
            eq(Long.toString(first)),
            anyString());
  }

  @Test void twoHundredOneRowsRotateAcrossRoundsWithoutStarvingTheTail() {
    List<Long> ids = new ArrayList<>();
    for (int i = 0; i < 201; i++) ids.add(staleRow());
    long first = ids.get(0); // id 升序即插入序：前缀失败行
    doThrow(new RuntimeException("audit down"))
        .doReturn(null)
        .when(audit)
        .record(
            eq("export-approval-cleanup"),
            eq(ExportApprovalStaleCleanupService.ACTION_EXPIRED),
            eq(Long.toString(first)),
            anyString());
    // 第1轮：扫描前200（游标从头），首行审计失败整体回滚，其余199成功，游标推进到第200行。
    assertThat(staleCleanups.sweep()).isEqualTo(199);
    assertThat(row(first).get("status")).isEqualTo("QUEUED");
    // 第2轮：游标之后仅第201行，清扫尾段后回绕。
    assertThat(staleCleanups.sweep()).isEqualTo(1);
    // 第3轮：回绕到头，重试首行（审计恢复正常）。
    assertThat(staleCleanups.sweep()).isEqualTo(1);
    assertThat(row(first).get("status")).isEqualTo("FAILED");
    // 201 行全部终态；审计目标 201 个唯一（首行含 1 次失败尝试 + 1 次回绕重试成功 = 2 次）。
    assertThat(
            jdbc.queryForObject(
                "select count(*) from dataset_execution_jobs where status='FAILED'", Long.class))
        .isEqualTo(201);
    ArgumentCaptor<String> targets = ArgumentCaptor.forClass(String.class);
    verify(audit, times(202))
        .record(
            eq("export-approval-cleanup"),
            eq(ExportApprovalStaleCleanupService.ACTION_EXPIRED),
            targets.capture(),
            anyString());
    var invocationsPerTarget =
        targets.getAllValues().stream()
            .collect(java.util.stream.Collectors.groupingBy(t -> t, java.util.stream.Collectors.counting()));
    assertThat(invocationsPerTarget).hasSize(201); // 201 个唯一自身事件目标
    assertThat(invocationsPerTarget.get(Long.toString(first))).isEqualTo(2L); // 失败尝试 + 回绕重试
  }

  private long staleRow() {
    return frozenJob(
        ApprovalState.APPROVED, RULES, 5000L, 4_000_000L, Instant.now().minusSeconds(5));
  }
}
