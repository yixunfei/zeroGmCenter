package com.gmweb.datasource;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonInclude;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import java.time.Instant;
import java.util.List;
import java.util.Map;

public final class DataContract {
  private DataContract() {}
  public enum ValueType { STRING, INTEGER, DECIMAL, BOOLEAN, DATE, DATETIME, OBJECT, ARRAY, UNKNOWN }
  public enum Operator { EQ, NE, GT, GTE, LT, LTE, IN, IS_NULL, NOT_NULL, IN_RELATIVE_TIME }
  public record DataObject(String namespace, String name, String kind) {}
  /**
   * H04-MYSQL-NUMERIC-READ: {@code nativeType} carries the MySQL column type descriptor
   * (DECIMAL(p,s) / BIGINT UNSIGNED); null keeps the legacy channel for every other connector.
   * The property is hidden from JSON only when null. A filter-only field may be used in a predicate.
   */
  public record Field(String name, ValueType type,
      @JsonInclude(JsonInclude.Include.NON_NULL) String nativeType, boolean nullable,
      @JsonInclude(JsonInclude.Include.NON_DEFAULT) boolean filterOnly,
      @JsonInclude(JsonInclude.Include.NON_EMPTY) List<String> nestedPaths) {
    public Field {
      nestedPaths = nestedPaths == null ? List.of() : List.copyOf(nestedPaths);
    }
    public Field(String name, ValueType type, String nativeType, boolean nullable, boolean filterOnly) {
      this(name, type, nativeType, nullable, filterOnly, null);
    }
    public Field(String name, ValueType type, String nativeType, boolean nullable) {
      this(name, type, nativeType, nullable, false);
    }
    /** Convenience for existing callers; nativeType stays null (legacy channel). */
    public Field(String name, ValueType type, boolean nullable) { this(name, type, null, nullable); }
  }
  /** Source requirements and resolved time bounds are attached by the platform. */
  public record Filter(@NotBlank String field, @NotNull Operator operator, Object value,
      @JsonIgnore Requirement requirement,
      @JsonInclude(JsonInclude.Include.NON_NULL) RelativeTime relativeTime,
      @JsonIgnore RelativeTime.Bounds timeBounds) {
    public enum Requirement { ANY, ROOT, ENFORCED_ROOT, FILTER_ONLY }

    public Filter {
      if (requirement == null) requirement = Requirement.ANY;
    }

    public Filter(String field, Operator operator, Object value) { this(field, operator, value, Requirement.ANY); }
    public Filter(String field, Operator operator, Object value, Requirement requirement) {
      this(field, operator, value, requirement, null, null);
    }
    public Filter requiring(Requirement required) { return new Filter(field, operator, value, required, relativeTime, timeBounds); }
    public Filter withValue(Object replacement) { return new Filter(field, operator, replacement, requirement, relativeTime, timeBounds); }
    public Filter mappedTo(String name) { return new Filter(name, operator, value, requirement, relativeTime, timeBounds); }
    public Filter withTimeBounds(RelativeTime.Bounds bounds) { return new Filter(field, operator, value, requirement, relativeTime, bounds); }
    public boolean usesRelativeTime() { return operator == Operator.IN_RELATIVE_TIME; }
    public Filter resolveTimeAt(Instant reference) {
      return usesRelativeTime() && timeBounds == null ? withTimeBounds(relativeTime.resolve(reference)) : this;
    }
    public RelativeTime.Bounds requireTimeBounds() {
      if (timeBounds == null) throw new IllegalArgumentException("相对时间条件缺少已解析的时间区间");
      return timeBounds;
    }
  }
  public record Sort(@NotBlank String field, boolean descending) {}
  public record ReadRequest(
      @Size(max = 128) String namespace,
      @NotBlank @Size(max = 200) String object,
      @NotNull @Size(min = 1, max = 100) List<@NotBlank String> fields,
      @NotNull @Size(max = 30) List<@Valid Filter> filters,
      @NotNull @Size(max = 5) List<@Valid Sort> sort,
      @Min(1) @Max(200) int limit, @Valid Aggregation aggregation, HttpPagination httpPagination,
      HttpOffsetPagination httpOffsetPagination, HttpCursorPagination httpCursorPagination,
      @JsonInclude(JsonInclude.Include.NON_NULL) ConditionGroup filterGroup) {
    public ReadRequest(String namespace, String object, List<String> fields, List<Filter> filters, List<Sort> sort, int limit,
        Aggregation aggregation, HttpPagination httpPagination, HttpOffsetPagination httpOffsetPagination,
        HttpCursorPagination httpCursorPagination) {
      this(namespace, object, fields, filters, sort, limit, aggregation, httpPagination,
          httpOffsetPagination, httpCursorPagination, null);
    }

    public boolean hasFilters() { return filterGroup != null || (filters != null && !filters.isEmpty()); }
    public ReadRequest resolveRelativeTime(Instant reference) {
      if (filters.stream().noneMatch(Filter::usesRelativeTime)
          && (filterGroup == null || filterGroup.leaves().stream().noneMatch(Filter::usesRelativeTime))) return this;
      var resolved = filters.stream().map(filter -> filter.resolveTimeAt(reference)).toList();
      var group = filterGroup == null ? null : filterGroup.mapFilters(filter -> filter.resolveTimeAt(reference));
      return new ReadRequest(namespace, object, fields, resolved, sort, limit, aggregation, httpPagination,
          httpOffsetPagination, httpCursorPagination, group);
    }
    public ReadRequest(String namespace, String object, List<String> fields, List<Filter> filters, List<Sort> sort, int limit) {
      this(namespace, object, fields, filters, sort, limit, null, null, null, null);
    }
    public ReadRequest(String namespace, String object, List<String> fields, List<Filter> filters, List<Sort> sort, int limit, Aggregation aggregation) {
      this(namespace, object, fields, filters, sort, limit, aggregation, null, null, null);
    }
    /** Kept for existing callers that register at most the page protocol; other slots stay null. */
    public ReadRequest(String namespace, String object, List<String> fields, List<Filter> filters, List<Sort> sort, int limit,
        Aggregation aggregation, HttpPagination httpPagination) {
      this(namespace, object, fields, filters, sort, limit, aggregation, httpPagination, null, null);
    }
    /** Kept for the offset slice; the cursor slot stays null. */
    public ReadRequest(String namespace, String object, List<String> fields, List<Filter> filters, List<Sort> sort, int limit,
        Aggregation aggregation, HttpPagination httpPagination, HttpOffsetPagination httpOffsetPagination) {
      this(namespace, object, fields, filters, sort, limit, aggregation, httpPagination, httpOffsetPagination, null);
    }
  }
  /**
   * Registered page/pageSize pagination contract for exactly one HTTP endpoint (dataset binding).
   * The adapter constructs every request from these parameters only and never requests URLs
   * returned by the server. Pages start at 1. Completion requires the explicit boolean end
   * marker; a short page never implies completion. Field paths are dot paths relative to the
   * response object (after the binding namespace is applied). Budgets count every real HTTP
   * request including bounded retries and every response body byte.
   */
  public record HttpPagination(
      @NotBlank @Size(max = 128) String itemsField,
      @NotBlank @Size(max = 128) String hasNextField,
      @Size(max = 128) String pageEchoField,
      @NotBlank @Size(max = 64) String pageParam,
      @NotBlank @Size(max = 64) String pageSizeParam,
      @Min(1) @Max(1000) int pageSize,
      @Min(1) @Max(100000) long maxRequests,
      @Min(1) @Max(10000000) long maxRows,
      @Min(1024) @Max(1000000000) long maxBytes,
      @Min(1000) @Max(3600000) long maxDurationMs) {
    private static final String TOKEN = "[A-Za-z0-9_-]{1,64}";
    private static final String DOT_PATH = TOKEN + "(\\." + TOKEN + ")*";
    public HttpPagination {
      if (itemsField == null || !itemsField.matches(DOT_PATH) || itemsField.length() > 128)
        throw new IllegalArgumentException("分页数据字段必须是 1-64 字符的字母、数字、下划线或连字符点路径");
      if (hasNextField == null || !hasNextField.matches(DOT_PATH) || hasNextField.length() > 128)
        throw new IllegalArgumentException("分页结束标记字段必须是有效的点路径");
      if (pageEchoField != null && pageEchoField.isBlank()) pageEchoField = null;
      if (pageEchoField != null && !pageEchoField.matches(DOT_PATH))
        throw new IllegalArgumentException("页码回显字段必须是有效的点路径，或留空表示不校验");
      if (pageParam == null || !pageParam.matches(TOKEN) || pageSizeParam == null || !pageSizeParam.matches(TOKEN))
        throw new IllegalArgumentException("分页参数名只能包含字母、数字、下划线或连字符（1-64 字符）");
      if (pageSize < 1 || pageSize > 1000) throw new IllegalArgumentException("每页数量应为 1–1000 行");
      if (maxRequests < 1 || maxRequests > 100000) throw new IllegalArgumentException("总请求数预算应为 1–100000");
      if (maxRows < 1 || maxRows > 10000000) throw new IllegalArgumentException("总行数预算应为 1–10000000");
      if (maxBytes < 1024 || maxBytes > 1000000000) throw new IllegalArgumentException("总字节数预算应在 1KB–1GB 之间");
      if (maxDurationMs < 1000 || maxDurationMs > 3600000) throw new IllegalArgumentException("总耗时预算应为 1 秒–1 小时");
    }
  }
  /**
   * Registered offset/limit pagination contract for exactly one HTTP endpoint (dataset binding),
   * mutually exclusive with {@link HttpPagination} at the registration layer. The adapter
   * constructs every request from these parameters only and never requests URLs returned by the
   * server. Offsets start at 0 and advance by the fixed registered {@code limit} regardless of how
   * many rows a window actually returned; completion requires the explicit boolean end marker.
   * Validation mirrors {@link HttpPagination} field for field (same budget domains) so both modes
   * share one numeric range policy.
   */
  public record HttpOffsetPagination(
      @NotBlank @Size(max = 128) String itemsField,
      @NotBlank @Size(max = 128) String hasNextField,
      @Size(max = 128) String offsetEchoField,
      @NotBlank @Size(max = 64) String offsetParam,
      @NotBlank @Size(max = 64) String limitParam,
      @Min(1) @Max(1000) int limit,
      @Min(1) @Max(100000) long maxRequests,
      @Min(1) @Max(10000000) long maxRows,
      @Min(1024) @Max(1000000000) long maxBytes,
      @Min(1000) @Max(3600000) long maxDurationMs) {
    private static final String TOKEN = "[A-Za-z0-9_-]{1,64}";
    private static final String DOT_PATH = TOKEN + "(\\." + TOKEN + ")*";
    public HttpOffsetPagination {
      if (itemsField == null || !itemsField.matches(DOT_PATH) || itemsField.length() > 128)
        throw new IllegalArgumentException("分页数据字段必须是 1-64 字符的字母、数字、下划线或连字符点路径");
      if (hasNextField == null || !hasNextField.matches(DOT_PATH) || hasNextField.length() > 128)
        throw new IllegalArgumentException("分页结束标记字段必须是有效的点路径");
      if (offsetEchoField != null && offsetEchoField.isBlank()) offsetEchoField = null;
      if (offsetEchoField != null && !offsetEchoField.matches(DOT_PATH))
        throw new IllegalArgumentException("offset 回显字段必须是有效的点路径，或留空表示不校验");
      if (offsetParam == null || !offsetParam.matches(TOKEN) || limitParam == null || !limitParam.matches(TOKEN))
        throw new IllegalArgumentException("分页参数名只能包含字母、数字、下划线或连字符（1-64 字符）");
      if (limit < 1 || limit > 1000) throw new IllegalArgumentException("每窗口行数应为 1–1000 行");
      if (maxRequests < 1 || maxRequests > 100000) throw new IllegalArgumentException("总请求数预算应为 1–100000");
      if (maxRows < 1 || maxRows > 10000000) throw new IllegalArgumentException("总行数预算应为 1–10000000");
      if (maxBytes < 1024 || maxBytes > 1000000000) throw new IllegalArgumentException("总字节数预算应在 1KB–1GB 之间");
      if (maxDurationMs < 1000 || maxDurationMs > 3600000) throw new IllegalArgumentException("总耗时预算应为 1 秒–1 小时");
    }
  }
  /**
   * Registered cursor pagination contract for exactly one HTTP endpoint (dataset binding),
   * mutually exclusive with {@link HttpPagination} and {@link HttpOffsetPagination} at the
   * registration layer. The adapter sends the opaque cursor token via the registered
   * {@code cursorParam} (omitted on the very first request), reads the next token from the
   * registered {@code nextCursorField} and the completion proof from the boolean
   * {@code hasNextField}; the registered {@code pageSize} bounds every page. A missing/blank next
   * token while {@code hasNext=true} is a protocol failure (an empty cursor must never be sent);
   * completion is confirmed only by the explicit {@code hasNext=false} — a short page never
   * implies completion. The token is treated as opaque: it is validated to a safe character set,
   * length-capped and percent-encoded on the wire, never parsed and never used to build any part
   * of the URL other than the registered query parameter; URLs returned by the server are never
   * requested. Validation mirrors the other two contracts field for field (same budget domains).
   */
  public record HttpCursorPagination(
      @NotBlank @Size(max = 128) String itemsField,
      @NotBlank @Size(max = 128) String hasNextField,
      @NotBlank @Size(max = 128) String nextCursorField,
      @NotBlank @Size(max = 64) String cursorParam,
      @Size(max = 64) String pageSizeParam,
      @Min(1) @Max(1000) int pageSize,
      @Min(1) @Max(100000) long maxRequests,
      @Min(1) @Max(10000000) long maxRows,
      @Min(1024) @Max(1000000000) long maxBytes,
      @Min(1000) @Max(3600000) long maxDurationMs) {
    /** Opaque-but-safe token alphabet: letters, digits and -_.~ (the unreserved URI characters). */
    private static final String CURSOR_TOKEN = "[A-Za-z0-9_.~-]{1,512}";
    private static final String DOT_PATH = "[A-Za-z0-9_-]{1,64}(\\.[A-Za-z0-9_-]{1,64})*";
    public HttpCursorPagination {
      if (itemsField == null || !itemsField.matches(DOT_PATH) || itemsField.length() > 128)
        throw new IllegalArgumentException("分页数据字段必须是 1-64 字符的字母、数字、下划线或连字符点路径");
      if (hasNextField == null || !hasNextField.matches(DOT_PATH) || hasNextField.length() > 128)
        throw new IllegalArgumentException("分页结束标记字段必须是有效的点路径");
      if (nextCursorField == null || !nextCursorField.matches(DOT_PATH) || nextCursorField.length() > 128)
        throw new IllegalArgumentException("下一页游标字段必须是有效的点路径");
      if (cursorParam == null || !cursorParam.matches("[A-Za-z0-9_-]{1,64}"))
        throw new IllegalArgumentException("分页参数名只能包含字母、数字、下划线或连字符（1-64 字符）");
      if (pageSizeParam != null && pageSizeParam.isBlank()) pageSizeParam = null;
      if (pageSizeParam != null && !pageSizeParam.matches("[A-Za-z0-9_-]{1,64}"))
        throw new IllegalArgumentException("页大小参数名只能包含字母、数字、下划线或连字符，或留空表示不发送");
      if (pageSize < 1 || pageSize > 1000) throw new IllegalArgumentException("每页数量应为 1–1000 行");
      if (maxRequests < 1 || maxRequests > 100000) throw new IllegalArgumentException("总请求数预算应为 1–100000");
      if (maxRows < 1 || maxRows > 10000000) throw new IllegalArgumentException("总行数预算应为 1–10000000");
      if (maxBytes < 1024 || maxBytes > 1000000000) throw new IllegalArgumentException("总字节数预算应在 1KB–1GB 之间");
      if (maxDurationMs < 1000 || maxDurationMs > 3600000) throw new IllegalArgumentException("总耗时预算应为 1 秒–1 小时");
    }
    /** Structural validation of one server-supplied cursor token; null/blank fails immediately. */
    public void requireValidCursor(String cursor) {
      if (cursor == null || cursor.isBlank() || !cursor.trim().equals(cursor) || !cursor.matches(CURSOR_TOKEN))
        throw new IllegalArgumentException("服务端返回的游标为空或包含不支持的字符，分页协议不一致");
    }
    /** Structural validation that succeeds only for a present, structurally valid cursor. */
    public boolean isValidCursor(String cursor) {
      return cursor != null && !cursor.isBlank() && cursor.trim().equals(cursor) && cursor.matches(CURSOR_TOKEN);
    }
  }
  public record ReadResult(List<Field> fields, List<Map<String, Object>> rows, boolean truncated,
      String completeness, long elapsedMs, @JsonInclude(JsonInclude.Include.NON_NULL) ReadReceipt receipt) {
    public ReadResult(List<Field> fields, List<Map<String, Object>> rows, boolean truncated, String completeness, long elapsedMs) {
      this(fields, rows, truncated, completeness, elapsedMs, null);
    }
    public ReadResult withReceipt(ReadReceipt value) {
      return new ReadResult(fields, rows, truncated, completeness, elapsedMs, value);
    }
  }
  public enum ReadOrigin { SOURCE, CACHE, SHARED }
  public record ReadReceipt(Instant fetchedAt, ReadOrigin origin, boolean approximateMetrics, boolean drilldown,
      @JsonInclude(JsonInclude.Include.NON_NULL) String drilldownToken) {
    public ReadReceipt(Instant fetchedAt, ReadOrigin origin, boolean approximateMetrics, boolean drilldown) {
      this(fetchedAt, origin, approximateMetrics, drilldown, null);
    }
  }
  public record Probe(boolean success, String message, String serverVersion, boolean extensionReady,
      long latencyMs, String verification) {}
  public record Capability(ConnectorType databaseType, String label, boolean installed,
      boolean discovery, boolean filtering, boolean sorting, boolean preview, String description) {}
}
