package com.gmweb.routing;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.gmweb.datasource.DataContract.*;
import com.gmweb.datasource.TimeBucket;
import com.gmweb.datasource.ConditionGroup;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import java.util.List;
import java.util.Map;

public final class RoutingContract {
  private RoutingContract() {}
  public enum ScopeValue { GAME_KEY, ENVIRONMENT_KEY, REGION_KEY, CHANNEL_KEY, ZONE_NAME, ZONE_ID }
  public enum Distribution { DEDICATED_OBJECT, SHARED_OBJECT }
  public record Context(Long environmentId, String regionKey, String channelKey, Long zoneId) {}
  public record FieldMapping(@NotBlank String logical, @NotBlank String physical,
      @JsonInclude(JsonInclude.Include.NON_EMPTY) List<String> nestedPaths) {
    public FieldMapping {
      nestedPaths = nestedPaths == null ? List.of() : List.copyOf(nestedPaths);
    }
    public FieldMapping(String logical, String physical) { this(logical, physical, null); }
  }
  public record ScopeColumn(@NotNull ScopeValue value, @NotBlank String field) {}
  public record DatasetForm(@Positive long gameId, @NotBlank @Pattern(regexp = "[a-zA-Z][a-zA-Z0-9_.-]{0,79}") String key,
      @NotBlank @Size(max = 160) String name, @NotEmpty @Size(max = 100) List<Field> fields, long version) {}
  public record BindingForm(@Positive long datasetId, @Positive long dataSourceId, @NotBlank @Size(max = 160) String name,
      @Size(max = 128) String namespace, @NotBlank @Size(max = 200) String object,
      @NotEmpty @Size(max = 100) List<@Valid FieldMapping> mapping,
      @NotNull @Size(max = 15) List<@Valid Filter> fixedFilters,
      @NotNull @Size(max = 6) List<@Valid ScopeColumn> scopeColumns, @NotNull Distribution distribution, boolean enabled, long version,
      @Valid HttpPagination httpPagination, @Valid HttpOffsetPagination httpOffsetPagination,
      @Valid HttpCursorPagination httpCursorPagination) {
    /** Kept for existing callers; registering at most one protocol leaves the others null. */
    public BindingForm(long datasetId, long dataSourceId, String name, String namespace, String object,
        List<FieldMapping> mapping, List<Filter> fixedFilters, List<ScopeColumn> scopeColumns,
        Distribution distribution, boolean enabled, long version, HttpPagination httpPagination) {
      this(datasetId, dataSourceId, name, namespace, object, mapping, fixedFilters, scopeColumns,
          distribution, enabled, version, httpPagination, null, null);
    }
    /** Kept for the offset slice; the cursor slot stays null. */
    public BindingForm(long datasetId, long dataSourceId, String name, String namespace, String object,
        List<FieldMapping> mapping, List<Filter> fixedFilters, List<ScopeColumn> scopeColumns,
        Distribution distribution, boolean enabled, long version, HttpPagination httpPagination,
        HttpOffsetPagination httpOffsetPagination) {
      this(datasetId, dataSourceId, name, namespace, object, mapping, fixedFilters, scopeColumns,
          distribution, enabled, version, httpPagination, httpOffsetPagination, null);
    }
  }
  public record RouteForm(@Positive long datasetId, @Positive long bindingId, @NotBlank @Size(max = 120) String name,
      @NotNull @Valid ScopePolicy scope, @Min(0) @Max(10000) int priority, boolean enabled, long version) {}
  public record GrantForm(@Positive long datasetId, @NotBlank String subjectType, @NotBlank String subject,
      @NotNull @Valid ScopePolicy scope) {}
  public record DatasetView(long id, long gameId, String key, String name, List<Field> fields, long version) {}
  public record BindingView(long id, long datasetId, long dataSourceId, String name, String namespace, String object,
      List<FieldMapping> mapping, List<Filter> fixedFilters, List<ScopeColumn> scopeColumns, Distribution distribution,
      boolean enabled, long version, HttpPagination httpPagination, HttpOffsetPagination httpOffsetPagination,
      HttpCursorPagination httpCursorPagination) {
    /** Kept for existing callers; a binding carries at most one pagination registration. */
    public BindingView(long id, long datasetId, long dataSourceId, String name, String namespace, String object,
        List<FieldMapping> mapping, List<Filter> fixedFilters, List<ScopeColumn> scopeColumns, Distribution distribution,
        boolean enabled, long version, HttpPagination httpPagination) {
      this(id, datasetId, dataSourceId, name, namespace, object, mapping, fixedFilters, scopeColumns,
          distribution, enabled, version, httpPagination, null, null);
    }
    /** Kept for the offset slice; the cursor slot stays null. */
    public BindingView(long id, long datasetId, long dataSourceId, String name, String namespace, String object,
        List<FieldMapping> mapping, List<Filter> fixedFilters, List<ScopeColumn> scopeColumns, Distribution distribution,
        boolean enabled, long version, HttpPagination httpPagination, HttpOffsetPagination httpOffsetPagination) {
      this(id, datasetId, dataSourceId, name, namespace, object, mapping, fixedFilters, scopeColumns,
          distribution, enabled, version, httpPagination, httpOffsetPagination, null);
    }
  }
  public record RouteView(long id, long datasetId, long bindingId, String name, ScopePolicy scope, int priority, boolean enabled, long version) {}
  public record GrantView(long id, long datasetId, String subjectType, String subject, ScopePolicy scope) {}
  public record Candidate(long routeId, String name, boolean matched, boolean enabled, int priority, String reason) {}
  public record Resolution(String status, RouteView route, BindingView binding, List<Candidate> candidates,
      List<Filter> enforcedFilters, Map<String, Long> versions) {}
  public record PreviewRequest(@NotNull @Valid Context context, @NotEmpty @Size(max = 100) List<String> fields,
      @NotNull @Size(max = 10) List<@Valid Filter> filters, @NotNull @Size(max = 5) List<@Valid Sort> sort,
      @Min(1) @Max(200) int limit, @Valid com.gmweb.datasource.Aggregation aggregation,
      @JsonInclude(JsonInclude.Include.NON_NULL) ConditionGroup filterGroup) {
    public PreviewRequest(Context context, List<String> fields, List<Filter> filters, List<Sort> sort, int limit,
        com.gmweb.datasource.Aggregation aggregation) {
      this(context, fields, filters, sort, limit, aggregation, null);
    }
    public PreviewRequest(Context context, List<String> fields, List<Filter> filters, List<Sort> sort, int limit) {
      this(context, fields, filters, sort, limit, null);
    }
    public List<Filter> allFilters() {
      if (filterGroup == null || filters == null) return filters;
      var result = new java.util.ArrayList<>(filters);
      result.addAll(filterGroup.leaves());
      return java.util.Collections.unmodifiableList(result);
    }
    public boolean hasRelativeTime() {
      return filters != null && allFilters().stream().anyMatch(filter -> filter != null && filter.usesRelativeTime());
    }
  }
  public record Drilldown(@NotNull @Valid PreviewRequest definition,
      @NotNull @Size(min = 1, max = 3) Map<@NotBlank @Size(max = 100) String, Object> group,
      @Size(max = 84) String drilldownToken) {}

  public record ExecutionStamp(long datasetId, long routeId, long bindingId, long connectionId, Map<String, Long> versions) {
    private static final String QUERY_DEFINITION_VERSION = "queryDefinition";

    /** An older planner cannot match a stamp for a definition it could parse only partially. */
    public ExecutionStamp withQueryDefinitionVersion() {
      return withQueryDefinitionVersion(1L);
    }

    public ExecutionStamp withQueryDefinitionVersion(long version) {
      var extended = new java.util.LinkedHashMap<>(versions);
      extended.put(QUERY_DEFINITION_VERSION, version);
      return new ExecutionStamp(datasetId, routeId, bindingId, connectionId, Map.copyOf(extended));
    }

    public boolean versionedQueryDefinition() {
      return versions != null && versions.containsKey(QUERY_DEFINITION_VERSION);
    }

    public long queryDefinitionVersion() {
      return versionedQueryDefinition() ? versions.get(QUERY_DEFINITION_VERSION) : 0L;
    }

    public Map<String, Long> routingVersions() {
      if (!versionedQueryDefinition()) return versions;
      var routing = new java.util.LinkedHashMap<>(versions);
      routing.remove(QUERY_DEFINITION_VERSION);
      return Map.copyOf(routing);
    }
  }
  public record PreviewPlan(long datasetId, String datasetName, String sourceType, String routeName,
      Context context, int limit, int maxBytes, int timeoutSeconds, int enforcedConditionCount,
      String paginationMode, ExecutionStamp stamp, List<String> notices,
      @JsonInclude(JsonInclude.Include.NON_NULL) TimeBucket.Support timeBucketSupport) {
    public PreviewPlan(long datasetId, String datasetName, String sourceType, String routeName,
        Context context, int limit, int maxBytes, int timeoutSeconds, int enforcedConditionCount,
        String paginationMode, ExecutionStamp stamp, List<String> notices) {
      this(datasetId, datasetName, sourceType, routeName, context, limit, maxBytes, timeoutSeconds,
          enforcedConditionCount, paginationMode, stamp, notices, null);
    }
  }
}
