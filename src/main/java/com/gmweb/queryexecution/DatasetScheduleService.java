package com.gmweb.queryexecution;

import com.gmweb.queryexecution.ExecutionContract.*;
import com.gmweb.routing.RoutingContextService;
import com.gmweb.security.*;
import com.gmweb.service.AuditService;
import java.time.*;
import java.util.*;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

@Service
public class DatasetScheduleService {
  private final DatasetScheduleRepository schedules;
  private final DatasetJobRepository jobs;
  private final DatasetJobService submissions;
  private final ExportPolicy policy;
  private final RoutingContextService contexts;
  private final AuditService audit;
  private final TransactionTemplate transactions;

  public DatasetScheduleService(
      DatasetScheduleRepository schedules,
      DatasetJobRepository jobs,
      DatasetJobService submissions,
      ExportPolicy policy,
      RoutingContextService contexts,
      AuditService audit,
      TransactionTemplate transactions) {
    this.schedules = schedules;
    this.jobs = jobs;
    this.submissions = submissions;
    this.policy = policy;
    this.contexts = contexts;
    this.audit = audit;
    this.transactions = transactions;
  }

  public List<DatasetSchedule> list(long game) {
    policy.permission("export:request");
    contexts.game(game);
    return schedules.findByTenantIdAndGameIdAndOwnerOrderByIdDesc(
        TenantContext.require(), game, DatasetJobService.actor());
  }

  @Transactional
  public DatasetSchedule save(Long id, ScheduleForm form) {
    policy.permission("query:manage");
    var item = id == null ? new DatasetSchedule() : owned(id);
    if (id != null && item.getVersion() != form.version())
      throw new IllegalStateException("计划已被修改，请刷新重试");
    var question = policy.require(form.questionId(), form.questionVersion());
    if (id == null
        && schedules.countByTenantIdAndOwner(TenantContext.require(), DatasetJobService.actor())
            >= 50) throw new IllegalStateException("每个账号最多创建 50 个计划");
    if (form.firstRunAt().isBefore(Instant.now().minusSeconds(300))
        || form.firstRunAt().isAfter(Instant.now().plusSeconds(5L * 365 * 86400)))
      throw new IllegalArgumentException("请选择未来的首次运行时间（5 年以内）");
    if (id != null && item.getGameId() != question.gameId())
      throw new IllegalArgumentException("计划不能移动到其他游戏项目");
    item.setTenantId(TenantContext.require());
    item.setGameId(question.gameId());
    item.setOwner(DatasetJobService.actor());
    item.setName(form.name().trim());
    item.setQuestionId(form.questionId());
    item.setQuestionVersion(form.questionVersion());
    item.setIntervalMinutes(form.intervalMinutes());
    item.setEnabled(form.enabled());
    item.setNextRunAt(form.firstRunAt());
    item.setUpdatedAt(Instant.now());
    item.setFailure(null);
    item = schedules.saveAndFlush(item);
    audit.record(
        item.getOwner(),
        "DATASET_SCHEDULE_SAVED",
        item.getId().toString(),
        "intervalMinutes=" + item.getIntervalMinutes());
    return item;
  }

  @Transactional
  public void pause(long id, long version) {
    policy.permission("query:manage");
    var item = owned(id);
    if (item.getVersion() != version) throw new IllegalStateException("计划已被修改，请刷新重试");
    item.setEnabled(false);
    item.setUpdatedAt(Instant.now());
    audit.record(item.getOwner(), "DATASET_SCHEDULE_PAUSED", "" + id, "当前执行保留；后续触发暂停");
  }

  @Transactional
  public void delete(long id, long version) {
    policy.permission("query:manage");
    var item = owned(id);
    if (item.getVersion() != version) throw new IllegalStateException("计划已被修改，请刷新重试");
    if (jobs.existsByScheduleIdAndStatusIn(id, List.of("QUEUED", "RUNNING")))
      throw new IllegalStateException("请先取消此计划的待执行任务");
    schedules.delete(item);
    audit.record(item.getOwner(), "DATASET_SCHEDULE_DELETED", "" + id, "历史任务保留");
  }

  /**
   * 计划触发入口受理事务（R5 §7.4）：计划行锁（{@link #owned}）与本事务边界保持——
   * 受理在计划锁事务内完成；同键同指纹复用、异指纹 409 在事务内分类。并发插入撞
   * uq_dataset_job_request 时整体回滚（含计划行更新），由 {@link #triggerOnce} 在新事务
   * 重查并重做版本/重叠校验。计划触发的题目版本取计划行保存值；format 与请求预算来自
   * 触发请求体（F-7/F-8），计划身份（scheduleId）进入同一指纹来源（F-2/F-16）。
   */
  @Transactional
  public JobView trigger(long id, long version, ExportRequest request) {
    policy.permission("query:manage");
    var item = owned(id);
    if (item.getVersion() != version) throw new IllegalStateException("计划已被修改，请刷新重试");
    if (jobs.existsByScheduleIdAndStatusIn(id, List.of("QUEUED", "RUNNING")))
      throw new IllegalStateException("此计划已有任务正在等待或执行");
    return submissions.submit(
        item.getQuestionId(),
        new ExportRequest(
            item.getQuestionVersion(),
            request.requestKey(),
            request.format(),
            request.requestedMaxRows(),
            request.requestedMaxBytes(),
            request.parameters()),
        id);
  }

  /**
   * 无事务计划触发门面（R5 §7.4）：仅分类最外层 uq_dataset_job_request 唯一键冲突——
   * 计划锁/租户锁/建行/审计整体回滚后，在唯一一次新事务重试中重做计划行锁、版本与
   * 重叠校验并重查锚：同指纹复用原行，异指纹受控 409（不暂停计划），仍无行重新受理；
   * 再次冲突按可重试错误传播。其他完整性异常原样传播，不吞、不误归为幂等成功。
   * 新事务由 TransactionTemplate 显式开启（本方法自身无 @Transactional，避免同类
   * 自调用绕过事务代理）。
   */
  public JobView triggerOnce(long id, long version, ExportRequest request) {
    try {
      return transactions.execute(status -> trigger(id, version, request));
    } catch (DataIntegrityViolationException conflict) {
      if (!ExportAdmissionService.isRequestKeyConflict(conflict)) throw conflict;
      return transactions.execute(status -> trigger(id, version, request));
    }
  }

  @Transactional
  public void dispatch(long id) {
    var item = schedules.lock(id).orElse(null);
    Instant now = Instant.now();
    if (item == null || !item.isEnabled() || item.getNextRunAt().isAfter(now)) return;
    Instant due = item.getNextRunAt();
    // Bounded misfire: one occurrence now; skip missed intervals and prohibit overlap.
    item.setNextRunAt(now.plusSeconds(item.getIntervalMinutes() * 60L));
    item.setUpdatedAt(now);
    if (jobs.existsByScheduleIdAndStatusIn(id, List.of("QUEUED", "RUNNING"))) return;
    try (var context =
        new BackgroundExecutionContext(
            item.getTenantId(), item.getGameId(), null, item.getOwner())) {
      try {
        policy.permission("query:manage");
        submissions.submitScheduled(
            item.getQuestionId(),
            new ExportRequest(
                item.getQuestionVersion(), "schedule-" + id + "-" + due.toEpochMilli()),
            id);
        item.setLastRunAt(now);
        item.setFailure(null);
      } catch (AccessDeniedException
          | ExportAdmissionRejectException
          | ExportAdmissionConflictException failure) {
        // 只捕获建行前的明确领域拒绝（权限/版本/装配/冲突/额度）；受理写入或审计阶段
        // 的异常（如审计失败、唯一键冲突）不属于领域拒绝，传播出本事务令计划/租户/
        // 任务/审计整体回滚（H20-ADMISSION-WIRING-DISPATCH-ATOMICITY-01）。
        item.setEnabled(false);
        item.setFailure("查询版本、权限、连接配置或队列额度发生变化，计划已暂停；请重新校验并保存");
        audit.record(item.getOwner(), "DATASET_SCHEDULE_BLOCKED", "" + id, item.getFailure());
      }
    }
  }

  private DatasetSchedule owned(long id) {
    var item = schedules.lock(id).orElseThrow(() -> new IllegalArgumentException("计划不存在"));
    if (!item.getTenantId().equals(TenantContext.require())
        || !item.getOwner().equals(DatasetJobService.actor()))
      throw new AccessDeniedException("无权访问此计划");
    contexts.game(item.getGameId());
    return item;
  }
}
