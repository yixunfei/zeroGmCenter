package com.gmweb.questions;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.gmweb.routing.RoutingContract.*;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import java.time.Instant;
import java.util.List;
import java.util.Map;

public final class QuestionContract {
  private QuestionContract() {}
  public enum Visibility { PRIVATE, TEAM, PROJECT }
  /** Independent presentation preference for a question's aggregate result; never part of the query definition. */
  public record Visualization(@NotBlank @Pattern(regexp = "table|bar|line") String view,
      @Size(max = 100) String group, @Size(max = 100) String metric) {}
  public record SharedVisualization(Visualization config, String contributor, Instant updatedAt) {}
  public record MetricFormat(@Size(max = 24) String unit, @Min(0) @Max(8) Integer fractionDigits) {}
  public record Presentation(@Size(max = 10) List<@NotBlank @Size(max = 100) String> runParameters,
      @Size(max = 8) Map<@NotBlank String, @NotNull @Size(max = 80) String> metricLabels,
      @JsonInclude(JsonInclude.Include.NON_NULL) @Size(max = 100) String title,
      @JsonInclude(JsonInclude.Include.NON_EMPTY) @Size(max = 8) Map<@NotBlank String, @NotNull @Valid MetricFormat> metricFormats) {
    public Presentation {
      runParameters = runParameters == null ? List.of() : runParameters;
      metricLabels = metricLabels == null ? Map.of() : metricLabels;
      metricFormats = metricFormats == null ? Map.of() : metricFormats;
    }
    public Presentation(List<String> runParameters, Map<String, String> metricLabels) {
      this(runParameters, metricLabels, null, Map.of());
    }
  }
  public record Form(@NotBlank @Size(max = 160) String name, @Size(max = 500) String description,
      @Positive long datasetId, @NotNull @Valid PreviewRequest definition, @NotNull Visibility visibility,
      Long teamId, @Min(0) Long version, @Valid Presentation presentation, @Valid Visualization defaultView) {
    public Form(String name, String description, long datasetId, PreviewRequest definition, Visibility visibility,
        Long teamId, long version) {
      this(name, description, datasetId, definition, visibility, teamId, Long.valueOf(version), null, null);
    }
  }
  public record View(long id, long gameId, long datasetId, String name, String description, String owner,
      Visibility visibility, Long teamId, PreviewRequest definition, ExecutionStamp stamp, long version,
      boolean editable, boolean favorite, Visualization visualization, SharedVisualization sharedVisualization,
      Presentation presentation, Instant updatedAt) {}
  public record Catalog(List<View> items, int page, boolean hasMore) {}
  public enum Kind { DETAIL, AGGREGATE }
  public record DirectoryItem(long id, String name, String owner, Visibility visibility, long version,
      boolean favorite, Kind kind, boolean available, Instant updatedAt) {}
  public record Directory(List<DirectoryItem> items, int page, boolean hasMore) {}
  public record ManagedView(DirectoryItem summary, View question, boolean editable, Long teamId, long gameId) {}
  public record Copy(@NotNull @Min(0) Long version, @NotBlank @Size(max = 160) String name) {}
  public record Sharing(@NotNull @Min(0) Long version, @NotNull Visibility visibility, Long teamId) {}
  public record GroupDetails(@NotNull @Min(0) Long version,
      @NotNull @Size(min = 1, max = 3) Map<@NotBlank @Size(max = 100) String, Object> group,
      @Size(max = 10) Map<@NotBlank @Size(max = 100) String, @NotNull Object> parameters,
      @Size(max = 84) String drilldownToken) {
    public GroupDetails {
      parameters = parameters == null ? Map.of() : parameters;
    }
  }
  public record TeamOption(long id, String name) {}
  public record Run(@Min(0) Long version, @Size(max = 10) Map<@NotBlank @Size(max = 100) String, @NotNull Object> parameters) {
    public Run {
      parameters = parameters == null ? Map.of() : parameters;
    }
  }
  public record Favorite(boolean favorite) {}
  public record PlanReview(PreviewPlan plan, boolean requiresReview) {}
}
