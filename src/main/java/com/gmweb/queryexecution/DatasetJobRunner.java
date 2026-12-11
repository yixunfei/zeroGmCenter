package com.gmweb.queryexecution;

import com.gmweb.queryexecution.ExecutionContract.Spec;
import com.gmweb.queryexecution.approval.ExportFormat;
import com.gmweb.routing.RoutingJson;
import com.gmweb.security.*;
import com.gmweb.service.AuditService;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;

@Service
public class DatasetJobRunner {
  private final DatasetJobStore store;
  private final DatasetStreamFactory streams;
  private final ExportArtifacts artifacts;
  private final ExportPolicy policy;
  private final RoutingJson json;
  private final AuditService audit;

  private record Active(long jobId, DatasetStream stream) {}

  private final Map<String, Active> active = new ConcurrentHashMap<>();

  public DatasetJobRunner(
      DatasetJobStore store,
      DatasetStreamFactory streams,
      ExportArtifacts artifacts,
      ExportPolicy policy,
      RoutingJson json,
      AuditService audit) {
    this.store = store;
    this.streams = streams;
    this.artifacts = artifacts;
    this.policy = policy;
    this.json = json;
    this.audit = audit;
  }

  public void run(long id) {
    DatasetJob job = store.claim(id);
    if (job == null) return;
    try (var context =
        new BackgroundExecutionContext(job.getTenantId(), job.getGameId(), null, job.getOwner())) {
      // 执行格式唯一边界（H20-EXPORT-APPROVAL-HTTP-READ-FACTS / R2；R3 修正上下文归属）：
      // claim 完成（行已 RUNNING、锁内领取门已判审批轴/四事实/有效期）后、读取源数据/
      // 创建 Writer/发布产物之前判定。format 为无值域 CHECK 的 VARCHAR(20)：NULL 保持
      // R3 §1.1.6 既有 claim 语义（视为 CSV）；非空值必须是可执行格式（当前 CSV/JSON），
      // 未知值或尚无 writer 的格式绝不允许继续，否则会把该行静默写成别种格式。
      // R3（H20-HTTP-READ-FACTS-UNSUPPORTED-FORMAT-AUDIT-TENANT-01）：store.fail 与失败
      // 审计都必须在本任务身份上下文内执行——标准 worker 线程无 TenantContext（普通
      // ThreadLocal 不继承请求租户），AuditService 空上下文默认租户 1，会把非 1 租户的
      // 失败审计写错归属并丢失 game scope；try-with-resources 保证成功、早退或异常均恢复
      // 进入前的 ThreadLocal/SecurityContext。上下文事实只取锁内 claim 返回的任务行。
      ExportFormat format =
          job.getFormat() == null ? ExportFormat.CSV : ExportFormat.parseOrNull(job.getFormat());
      if (format == null || !format.executable()) {
        fail(job, "导出格式当前不支持执行，请使用 CSV");
        return;
      }
      execute(job, format);
    }
  }

  private void execute(DatasetJob job, ExportFormat format) {
    String artifact = null;
    try {
      if (job.getAttempts() > 1) {
        artifacts.reclaimAbandonedAttempts(job.getId(), job.getLeaseToken(), job.getArtifactKey(),
            () -> store.renew(job.getId(), job.getLeaseToken()));
      }
      // 执行预算唯一值源：任务行冻结列。缺失/非正即失败关闭，不回落当前配置（R5 §4.1/§4.3）。
      FrozenExportBudget budget = FrozenExportBudget.of(job);
      Spec spec = json.read(job.getSpecJson(), Spec.class);
      TenantContext.setEnvironment(spec.definition().context().environmentId());
      TenantContext.setZone(spec.definition().context().zoneId());
      Runnable guard =
          () -> {
            policy.validate(job);
            store.renew(job.getId(), job.getLeaseToken());
            if (java.time.Instant.now().isAfter(job.getStartedAt().plusSeconds(1800)))
              throw new IllegalStateException("导出超过 30 分钟执行上限，请缩小范围");
          };
      try (var writer = artifacts.create(job.getId(), job.getLeaseToken(), budget.bytes(), format);
          var stream = spec.relativeTimeBounds().isEmpty() ? streams.open(spec.datasetId(), spec.definition(), spec.stamp(), guard)
              : streams.open(spec.datasetId(), spec.definition(), spec.stamp(), guard, spec.relativeTimeBounds())) {
        active.put(job.getLeaseToken(), new Active(job.getId(), stream));
        boolean jsonFormat = format == ExportFormat.JSON;
        long rows = 0;
        long reportedBytes = 0;
        String consistency;
        DatasetStream.Batch batch;
        do {
          batch = stream.next(200, budget.rows());
          consistency = batch.consistency();
          List<String> columns = batch.fields().stream().map(field -> field.name()).toList();
          writer.batch(batch.fields());
          for (var row : batch.rows())
            if (jsonFormat) writer.row(row);
            else
              writer.row(
                  columns.stream()
                      .map(row::get)
                      .map(
                          value ->
                              value instanceof Map || value instanceof Collection
                                  ? json.write(value)
                                  : value)
                      .toList());
          rows += batch.rows().size();
          store.progress(job.getId(), job.getLeaseToken(), rows, writer.bytes());
          reportedBytes = writer.bytes();
        } while (batch.hasMore());
        guard.run();
        // A downloadable file is published only after the stream's terminal batch carries the
        // cursor's completeness proof; for registered HTTP pagination this is the explicit
        // hasNext=false end marker. A read that failed, was cancelled or was closed early never
        // masquerades as complete, so no partial file is ever left downloadable.
        if (!stream.confirmedComplete())
          throw new IllegalStateException("读取未获完整性确认，导出文件不会发布，请重新创建导出");
        artifact = writer.publish();
        // JSON 在 publish 时写入固定收尾，最终字节与最后一次 progress 不同；把文件实际
        // 字节数持久化，下载 contentLength 才与产物一致。CSV 无收尾，调用序列不变。
        if (writer.bytes() != reportedBytes)
          store.progress(job.getId(), job.getLeaseToken(), rows, writer.bytes());
        policy.validate(job);
        store.succeed(job.getId(), job.getLeaseToken(), artifact, consistency);
        artifact = null;
      }
      audit.record(
          job.getOwner(),
          "DATASET_EXPORT_SUCCEEDED",
          job.getId().toString(),
          "attempt=" + job.getAttempts());
    } catch (Exception failure) {
      fail(job, safeMessage(failure));
    } finally {
      active.remove(job.getLeaseToken());
      if (artifact != null)
        try {
          artifacts.delete(artifact);
        } catch (Exception ignored) {
          /* Orphan sweep retries. */
        }
    }
  }

  private void fail(DatasetJob job, String message) {
    if (store.fail(job.getId(), job.getLeaseToken(), message))
      audit.record(job.getOwner(), "DATASET_EXPORT_FAILED", job.getId().toString(), message);
  }

  public void cancelLocal(long id) {
    active.values().stream()
        .filter(item -> item.jobId() == id)
        .forEach(item -> item.stream().close());
  }

  public void shutdown() {
    active.values().forEach(item -> item.stream().close());
  }

  private String safeMessage(Exception failure) {
    if (failure instanceof AccessDeniedException) return "执行账号的读取或导出权限已失效，请检查授权";
    if (failure instanceof IllegalArgumentException || failure instanceof IllegalStateException) {
      String value = Objects.toString(failure.getMessage(), "任务执行失败");
      return value.substring(0, Math.min(value.length(), 500));
    }
    return "导出读取或文件写入失败，请检查连接状态、可用空间和超时设置";
  }
}
