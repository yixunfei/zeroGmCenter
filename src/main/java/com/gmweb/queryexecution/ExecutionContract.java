package com.gmweb.queryexecution;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.gmweb.datasource.DataContract.Filter;
import com.gmweb.datasource.RelativeTime;
import com.gmweb.queryexecution.approval.ApprovalState;
import com.gmweb.queryexecution.approval.ExportFormat;
import com.gmweb.routing.DatasetQueryPlanner;
import com.gmweb.routing.RoutingContract.*;
import jakarta.validation.constraints.*;
import java.time.Instant;
import java.util.List;

public final class ExecutionContract {
  private ExecutionContract() {}

  /**
   * 导出受理请求（R5 §10.1）。{@code format} 缺省归一为 CSV（旧客户端与新入口不传格式
   * 即 CSV）；{@code requestedMaxRows/requestedMaxBytes} 为 0 表示不指定，负值由
   * 已接受四步归一化拒绝。归一在紧凑构造器完成，三入口共用同一事实来源。
   */
  public record ExportRequest(
      @NotNull @Min(0) Long version,
      @NotBlank @Pattern(regexp = "[a-zA-Z0-9-]{16,80}") String requestKey,
      ExportFormat format,
      @Min(0) long requestedMaxRows,
      @Min(0) long requestedMaxBytes,
      @Size(max = 10) java.util.Map<@NotBlank @Size(max = 100) String, @NotNull Object> parameters) {
    public ExportRequest {
      if (format == null) format = ExportFormat.CSV;
      parameters = parameters == null ? java.util.Map.of() : parameters;
    }

    /** 旧调用形态兼容：未指定格式与请求预算。 */
    public ExportRequest(long version, String requestKey) {
      this(version, requestKey, null, 0L, 0L, null);
    }
    public ExportRequest(long version, String requestKey, ExportFormat format, long requestedMaxRows,
        long requestedMaxBytes) {
      this(version, requestKey, format, requestedMaxRows, requestedMaxBytes, null);
    }
  }

  public record ScheduleForm(
      @NotBlank @Size(max = 160) String name,
      @Positive long questionId,
      @Min(0) long questionVersion,
      @Min(5) @Max(43200) int intervalMinutes,
      boolean enabled,
      @NotNull Instant firstRunAt,
      @Min(0) long version) {}

  public record Spec(long datasetId, @JsonIgnore PreviewRequest definition, ExecutionStamp stamp,
      @JsonInclude(JsonInclude.Include.NON_EMPTY) List<RelativeTime.Bounds> relativeTimeBounds) {
    public static final String VERSIONED_DEFINITION_JSON = "versionedDefinition";

    public Spec {
      relativeTimeBounds = relativeTimeBounds == null ? List.of() : List.copyOf(relativeTimeBounds);
      boolean relativeTime = definition != null && definition.hasRelativeTime();
      long expected = relativeTime ? definition.allFilters().stream().filter(Filter::usesRelativeTime).count() : 0;
      if (expected != relativeTimeBounds.size())
        throw new IllegalArgumentException("冻结查询定义与相对时间区间不一致");
      long version = stamp == null ? 0 : stamp.queryDefinitionVersion();
      boolean nested = definition != null && definition.filterGroup() != null && definition.filterGroup().hasNestedScope();
      if (nested != (version == DatasetQueryPlanner.NESTED_GROUP_VERSION)
          || (!nested && relativeTime != (version == DatasetQueryPlanner.RELATIVE_TIME_VERSION)))
        throw new IllegalArgumentException("冻结查询定义与执行版本不一致");
    }

    public Spec(long datasetId, PreviewRequest definition, ExecutionStamp stamp) {
      this(datasetId, definition, stamp, null);
    }

    @JsonCreator
    public static Spec read(@JsonProperty("datasetId") long datasetId, @JsonProperty("stamp") ExecutionStamp stamp,
        @JsonProperty("definition") PreviewRequest legacy,
        @JsonProperty(VERSIONED_DEFINITION_JSON) PreviewRequest versioned,
        @JsonProperty("relativeTimeBounds") List<RelativeTime.Bounds> relativeTimeBounds) {
      boolean requiresVersion = stamp != null && stamp.versionedQueryDefinition();
      if (requiresVersion ? legacy != null || versioned == null : versioned != null)
        throw new IllegalArgumentException("冻结查询定义与执行版本不一致");
      return new Spec(datasetId, requiresVersion ? versioned : legacy, stamp, relativeTimeBounds);
    }

    // Older application versions see an incomplete frozen spec and cannot review or execute it.
    @JsonProperty("definition") @JsonInclude(JsonInclude.Include.NON_NULL)
    public PreviewRequest legacyDefinition() {
      return stamp != null && stamp.versionedQueryDefinition() ? null : definition;
    }

    @JsonProperty(VERSIONED_DEFINITION_JSON) @JsonInclude(JsonInclude.Include.NON_NULL)
    public PreviewRequest versionedDefinition() {
      return stamp != null && stamp.versionedQueryDefinition() ? definition : null;
    }
  }

  public record JobView(
      long id,
      long questionId,
      String name,
      Long scheduleId,
      String status,
      ApprovalState approvalState,
      String format,
      int attempts,
      long rowCount,
      long byteCount,
      String failure,
      String consistency,
      Instant createdAt,
      Instant finishedAt,
      Instant expiresAt) {
    public static JobView of(DatasetJob job) {
      return new JobView(
          job.getId(),
          job.getQuestionId(),
          job.getName(),
          job.getScheduleId(),
          job.getStatus(),
          job.getApprovalState(),
          job.getFormat(),
          job.getAttempts(),
          job.getRowCount(),
          job.getByteCount(),
          job.getFailure(),
          job.getConsistency(),
          job.getCreatedAt(),
          job.getFinishedAt(),
          job.getExpiresAt());
    }
  }
}
