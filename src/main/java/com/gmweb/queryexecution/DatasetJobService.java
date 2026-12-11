package com.gmweb.queryexecution;

import com.gmweb.queryexecution.ExecutionContract.*;
import com.gmweb.routing.*;
import com.gmweb.security.TenantContext;
import java.util.List;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.data.domain.PageRequest;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 数据集导出任务服务（H20-EXPORT-APPROVAL-ADMISSION-WIRING / R1 起受理装配移交
 * {@link ExportAdmissionService}；列表/所有权/下载校验保持原语义）。
 */
@Service
public class DatasetJobService {
  private final DatasetJobRepository jobs;
  private final ExportPolicy policy;
  private final RoutingContextService contexts;
  private final ExportAdmissionService admission;
  private final TransactionTemplate transactions;

  public DatasetJobService(
      DatasetJobRepository jobs,
      ExportPolicy policy,
      RoutingContextService contexts,
      ExportAdmissionService admission,
      TransactionTemplate transactions) {
    this.jobs = jobs;
    this.policy = policy;
    this.contexts = contexts;
    this.admission = admission;
    this.transactions = transactions;
  }

  /**
   * 手动入口受理事务（R5 §7.4）：整个受理（授权/装配/判定/冻结/建行/审计）在本事务内
   * 完成；同键同指纹复用、异指纹 409 在事务内分类。并发插入撞 uq_dataset_job_request
   * 时异常传播并整体回滚，由 {@link #submitOnce} 在新事务重查。
   */
  @Transactional
  public JobView submit(long questionId, ExportRequest request, Long scheduleId) {
    return admission.admit(questionId, request, scheduleId);
  }

  /**
   * 无事务幂等门面（R5 §7.4）：手动入口最外层装配。仅分类最外层 uq_dataset_job_request
   * 唯一键冲突——回滚后在唯一一次新事务重试中重查锚（重查权限/上限）：同指纹复用原行，
   * 异指纹受控 409，仍无行则重新受理一次；再次冲突按可重试错误传播，不无限重试。
   * 其他完整性异常原样传播，不吞、不误归为幂等成功。新事务由 TransactionTemplate
   * 显式开启（本方法自身无 @Transactional，避免同类自调用绕过事务代理）。
   */
  public JobView submitOnce(long questionId, ExportRequest request, Long scheduleId) {
    try {
      return transactions.execute(status -> submit(questionId, request, scheduleId));
    } catch (DataIntegrityViolationException conflict) {
      if (!ExportAdmissionService.isRequestKeyConflict(conflict)) throw conflict;
      return transactions.execute(status -> submit(questionId, request, scheduleId));
    }
  }

  // Scheduler owns the surrounding short transaction and may pause on a domain validation failure.
  public JobView submitScheduled(long questionId, ExportRequest request, long scheduleId) {
    return admission.admit(questionId, request, scheduleId);
  }

  public record Catalog(List<JobView> items, int page, boolean hasMore) {}

  public Catalog list(long game, int page) {
    policy.permission("export:download");
    contexts.game(game);
    if (page < 0 || page > 10000) throw new IllegalArgumentException("页码超出范围");
    var result =
        jobs.findByTenantIdAndGameIdAndOwnerOrderByIdDesc(
            TenantContext.require(), game, actor(), PageRequest.of(page, 30));
    return new Catalog(result.stream().map(JobView::of).toList(), page, result.hasNext());
  }

  public DatasetJob owned(long id) {
    DatasetJob job = jobs.findById(id).orElseThrow(() -> new IllegalArgumentException("任务不存在"));
    if (!job.getTenantId().equals(TenantContext.require()) || !job.getOwner().equals(actor()))
      throw new AccessDeniedException("无权访问此任务");
    contexts.game(job.getGameId());
    return job;
  }

  public DatasetJob downloadable(long id) {
    policy.permission("export:download");
    DatasetJob job = owned(id);
    if (!"SUCCEEDED".equals(job.getStatus())
        || job.getArtifactKey() == null || job.getExpiresAt() == null
        || !job.getExpiresAt().isAfter(java.time.Instant.now()))
      throw new IllegalStateException("导出尚未完成或已过期");
    policy.validate(job);
    return job;
  }

  public static String actor() {
    var auth = SecurityContextHolder.getContext().getAuthentication();
    if (auth == null || !auth.isAuthenticated()) throw new AccessDeniedException("请重新登录");
    return auth.getName();
  }
}
