package com.gmweb.queryexecution;

import com.gmweb.queryexecution.ExecutionContract.*;
import com.gmweb.routing.RoutingJson;
import com.gmweb.security.*;
import com.gmweb.service.AuditService;
import com.gmweb.web.ApiResponse;
import jakarta.validation.Valid;
import java.io.IOException;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody;

@RestController
@RequestMapping("/api/data-platform")
@PreAuthorize("@authorizationService.has(authentication, 'query:read')")
public class DatasetExecutionController {
  private final DatasetJobService jobs;
  private final DatasetJobStore store;
  private final DatasetJobRunner runner;
  private final DatasetScheduleService schedules;
  private final ExportArtifacts artifacts;
  private final ExecutionLimits limits;
  private final RoutingJson json;
  private final AuditService audit;

  public DatasetExecutionController(
      DatasetJobService jobs,
      DatasetJobStore store,
      DatasetJobRunner runner,
      DatasetScheduleService schedules,
      ExportArtifacts artifacts,
      ExecutionLimits limits,
      RoutingJson json,
      AuditService audit) {
    this.jobs = jobs;
    this.store = store;
    this.runner = runner;
    this.schedules = schedules;
    this.artifacts = artifacts;
    this.limits = limits;
    this.json = json;
    this.audit = audit;
  }

  @GetMapping("/execution-limits")
  public ApiResponse<?> limits() {
    return ApiResponse.ok(limits);
  }

  @PostMapping("/questions/{id}/exports")
  public ApiResponse<?> export(@PathVariable long id, @Valid @RequestBody ExportRequest request) {
    // 手动入口（R5 §7.4）：无事务门面负责唯一键冲突分类与新事务重查，受理本体在同一受理服务事务内。
    return ApiResponse.ok(jobs.submitOnce(id, request, null));
  }

  @GetMapping("/jobs")
  public ApiResponse<?> list(
      @RequestParam long gameId, @RequestParam(defaultValue = "0") int page) {
    return ApiResponse.ok(jobs.list(gameId, page));
  }

  @PostMapping("/jobs/{id}/cancel")
  public ApiResponse<?> cancel(@PathVariable long id) {
    jobs.owned(id);
    store.cancel(id, TenantContext.require(), DatasetJobService.actor());
    runner.cancelLocal(id);
    audit.record(DatasetJobService.actor(), "DATASET_EXPORT_CANCELLED", "" + id, "用户取消");
    return ApiResponse.ok(null);
  }

  @GetMapping("/jobs/{id}/content")
  public ResponseEntity<StreamingResponseBody> download(@PathVariable long id) {
    DatasetJob job = jobs.downloadable(id);
    Spec spec = json.read(job.getSpecJson(), Spec.class);
    boolean jsonArtifact = job.getArtifactKey() != null && job.getArtifactKey().endsWith(".json");
    StreamingResponseBody body =
        output -> {
          try (var context =
              new BackgroundExecutionContext(
                  job.getTenantId(),
                  job.getGameId(),
                  spec.definition().context().environmentId(),
                  job.getOwner())) {
            TenantContext.setZone(spec.definition().context().zoneId());
            jobs.downloadable(id);
            audit.record(
                job.getOwner(),
                "DATASET_EXPORT_DOWNLOAD",
                "" + id,
                "开始传输；rows=" + job.getRowCount());
            try (var input = artifacts.open(job.getArtifactKey())) {
              byte[] buffer = new byte[64 * 1024];
              int size;
              while ((size = input.read(buffer)) >= 0) {
                jobs.downloadable(id);
                output.write(buffer, 0, size);
              }
            }
          } catch (RuntimeException failure) {
            throw new IOException("导出下载权限已变化或文件已过期");
          }
        };
    return ResponseEntity.ok()
        .header(
            "Content-Type",
            jsonArtifact ? "application/json; charset=utf-8" : "text/csv; charset=UTF-8")
        .header(
            "Content-Disposition",
            "attachment; filename=\"dataset-export-"
                + id
                + (jsonArtifact ? ".json" : ".csv")
                + "\"")
        .header("Cache-Control", "no-store")
        .header("X-Content-Type-Options", "nosniff")
        .contentLength(job.getByteCount())
        .body(body);
  }

  @GetMapping("/schedules")
  public ApiResponse<?> schedules(@RequestParam long gameId) {
    return ApiResponse.ok(schedules.list(gameId));
  }

  @PostMapping("/schedules")
  public ApiResponse<?> create(@Valid @RequestBody ScheduleForm form) {
    return ApiResponse.ok(schedules.save(null, form));
  }

  @PutMapping("/schedules/{id}")
  public ApiResponse<?> update(@PathVariable long id, @Valid @RequestBody ScheduleForm form) {
    return ApiResponse.ok(schedules.save(id, form));
  }

  @PostMapping("/schedules/{id}/pause")
  public ApiResponse<?> pause(
      @PathVariable long id, @Valid @RequestBody com.gmweb.questions.QuestionContract.Run request) {
    schedules.pause(id, request.version());
    return ApiResponse.ok(null);
  }

  @PostMapping("/schedules/{id}/trigger")
  public ApiResponse<?> trigger(@PathVariable long id, @Valid @RequestBody ExportRequest request) {
    // 计划触发入口（R5 §7.4）：计划锁事务 + 唯一键冲突分类门面，受理本体在同一受理服务事务内。
    return ApiResponse.ok(schedules.triggerOnce(id, request.version(), request));
  }

  @DeleteMapping("/schedules/{id}")
  public ApiResponse<?> delete(@PathVariable long id, @RequestParam long version) {
    schedules.delete(id, version);
    return ApiResponse.ok(null);
  }
}
