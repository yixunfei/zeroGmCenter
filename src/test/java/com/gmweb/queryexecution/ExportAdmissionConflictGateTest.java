package com.gmweb.queryexecution;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.gmweb.queryexecution.ExecutionContract.ExportRequest;
import com.gmweb.queryexecution.ExecutionContract.JobView;
import com.gmweb.routing.RoutingContextService;
import com.gmweb.security.BackgroundExecutionContext;
import com.gmweb.service.AuditService;
import java.time.Instant;
import java.util.Optional;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.transaction.support.TransactionCallback;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * H20-EXPORT-APPROVAL-ADMISSION-WIRING / R1 定向单元反例（R5 §7.4 冲突分类）：
 *
 * <ul>
 *   <li>仅 uq_dataset_job_request 唯一键冲突触发"新事务重查一次"的重试语义，重试只一次；</li>
 *   <li>其他完整性异常（外键/CHECK 等）原样传播，不吞掉、不误归为幂等成功；</li>
 *   <li>计划 triggerOnce 同样只分类请求键冲突（计划锁事务整体回滚后重做校验）。</li>
 * </ul>
 *
 * <p>本测试不启动 Spring 上下文；TransactionTemplate 与依赖全部桩化（execute 桩只负责
 * 执行回调，模拟真实事务边界），只验证门面分类行为。
 */
class ExportAdmissionConflictGateTest {

  private static final DataIntegrityViolationException REQUEST_KEY_CLASH =
      new DataIntegrityViolationException(
          "could not execute statement; constraint [uq_dataset_job_request]");
  private static final DataIntegrityViolationException FOREIGN_KEY_CLASH =
      new DataIntegrityViolationException(
          "could not execute statement; constraint [fk_dataset_job_schedule]");

  private final DatasetJobRepository jobs = mock(DatasetJobRepository.class);
  private final ExportPolicy policy = mock(ExportPolicy.class);
  private final RoutingContextService contexts = mock(RoutingContextService.class);
  private final ExportAdmissionService admission = mock(ExportAdmissionService.class);
  private final TransactionTemplate transactions = mock(TransactionTemplate.class);

  private final DatasetScheduleRepository schedules = mock(DatasetScheduleRepository.class);
  private final DatasetScheduleService scheduler =
      new DatasetScheduleService(
          schedules,
          jobs,
          new DatasetJobService(jobs, policy, contexts, admission, transactions),
          policy,
          contexts,
          mock(AuditService.class),
          transactions);

  @AfterEach
  void cleanContext() {
    org.springframework.security.core.context.SecurityContextHolder.clearContext();
  }

  @Test
  void requestKeyConflictIsRetriedExactlyOnceInANewTransaction() {
    DatasetJobService service =
        new DatasetJobService(jobs, policy, contexts, admission, transactions);
    JobView expected = view(7L);
    ExportRequest request = new ExportRequest(0, "key-1234567890abcdef");
    executeCallbacks();
    // 第一次受理事务撞请求键唯一约束（事务边界抛出并回滚）；重试事务重新受理成功
    // （新事务重查锚→同指纹复用/仍无行重建），只重试一次。
    java.util.concurrent.atomic.AtomicInteger calls = new java.util.concurrent.atomic.AtomicInteger();
    when(admission.admit(eq(1L), eq(request), eq(null)))
        .thenAnswer(
            invocation -> {
              if (calls.incrementAndGet() == 1) throw REQUEST_KEY_CLASH;
              return expected;
            });
    assertThat(service.submitOnce(1L, request, null)).isEqualTo(expected);
    verify(admission, times(2)).admit(eq(1L), eq(request), eq(null));
  }

  @Test
  void requestKeyConflictWithCauseChainIsStillClassified() {
    assertThat(ExportAdmissionService.isRequestKeyConflict(REQUEST_KEY_CLASH)).isTrue();
    assertThat(
            ExportAdmissionService.isRequestKeyConflict(
                new DataIntegrityViolationException(
                    "insert failed",
                    new IllegalStateException("...uq_dataset_job_request duplicate..."))))
        .isTrue();
    assertThat(ExportAdmissionService.isRequestKeyConflict(FOREIGN_KEY_CLASH)).isFalse();
    assertThat(ExportAdmissionService.isRequestKeyConflict(new DataIntegrityViolationException(
        "null", null))).isFalse();
  }

  @Test
  void otherIntegrityFailuresPropagateAndAreNotRetried() {
    DatasetJobService service =
        new DatasetJobService(jobs, policy, contexts, admission, transactions);
    ExportRequest request = new ExportRequest(0, "key-1234567890abcdef");
    executeCallbacks();
    when(admission.admit(eq(1L), eq(request), eq(null))).thenThrow(FOREIGN_KEY_CLASH);
    // 非请求键完整性异常：不吞、不重试，原样传播给最外层（绝不误归为幂等成功）。
    assertThatThrownBy(() -> service.submitOnce(1L, request, null)).isSameAs(FOREIGN_KEY_CLASH);
    verify(admission, times(1)).admit(eq(1L), eq(request), eq(null));
  }

  @Test
  void scheduleTriggerGateClassifiesOnlyRequestKeyConflicts() {
    ExportRequest request = new ExportRequest(3, "key-1234567890abcdef");
    JobView expected = view(11L);
    DatasetSchedule item = new DatasetSchedule();
    item.setTenantId(1L);
    item.setGameId(2L);
    item.setOwner("tester");
    item.setQuestionId(1L);
    item.setQuestionVersion(3L);
    item.setVersion(5L);
    when(schedules.lock(anyLong())).thenReturn(Optional.of(item));
    when(jobs.existsByScheduleIdAndStatusIn(anyLong(), any())).thenReturn(false);
    executeCallbacks();
    java.util.concurrent.atomic.AtomicInteger calls = new java.util.concurrent.atomic.AtomicInteger();
    when(admission.admit(eq(1L), any(ExportRequest.class), eq(9L)))
        .thenAnswer(
            invocation -> {
              if (calls.incrementAndGet() == 1) throw REQUEST_KEY_CLASH;
              return expected;
            });
    try (var ignored = new BackgroundExecutionContext(1L, 2L, null, "tester")) {
      assertThat(scheduler.triggerOnce(9L, 5L, request)).isEqualTo(expected);
      // 非请求键冲突：传播且不重试（门面不吞任何完整性异常）。
      when(admission.admit(eq(1L), any(ExportRequest.class), eq(9L))).thenThrow(FOREIGN_KEY_CLASH);
      assertThatThrownBy(() -> scheduler.triggerOnce(9L, 5L, request)).isSameAs(FOREIGN_KEY_CLASH);
    }
    // 两次 triggerOnce 共调用三次：第一次（冲突）+ 重试（成功）+ 第三次（外键异常传播，不重试）。
    verify(admission, times(3)).admit(eq(1L), any(ExportRequest.class), eq(9L));
  }

  /** 让桩化的事务模板真实执行回调（模拟事务边界内运行受理逻辑）。 */
  @SuppressWarnings("unchecked")
  private void executeCallbacks() {
    when(transactions.execute(any()))
        .thenAnswer(
            invocation -> {
              TransactionCallback<?> callback =
                  (TransactionCallback<Object>) invocation.getArgument(0);
              return callback.doInTransaction(null);
            });
  }

  private static JobView view(long id) {
    return new JobView(
        id, 1L, "Players", null, "QUEUED", null, "CSV", 0, 0, 0, null, null, Instant.EPOCH, null, null);
  }
}
