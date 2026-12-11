package com.gmweb.datasource;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.gmweb.datasource.DataContract.*;
import java.util.*;

/** Hard result budget shared by all connectors. Large values fail instead of being silently truncated. */
public final class ResultCollector {
  private static final ObjectMapper JSON = new ObjectMapper().findAndRegisterModules();
  private final List<Map<String, Object>> rows = new ArrayList<>();
  private final int limit;
  private final List<Field> fields;
  private final long started = System.nanoTime();
  private long bytes;
  private boolean truncated;

  public ResultCollector(ReadRequest request, List<Field> metadata) {
    this(request.limit(), request.fields().stream().map(name -> QuerySafety.field(metadata, name)).toList());
  }

  public ResultCollector(int limit, List<Field> fields) {
    this.limit = limit;
    this.fields = List.copyOf(fields);
  }

  public boolean add(Map<String, Object> row) {
    if (rows.size() >= limit) { truncated = true; return false; }
    try { bytes += JSON.writeValueAsBytes(row).length; }
    catch (Exception e) { throw new IllegalArgumentException("结果包含无法显示的类型"); }
    if (bytes > 1_000_000) throw new IllegalArgumentException("预览超过 1 MB，请缩小字段或行数范围");
    rows.add(row);
    return true;
  }

  public ReadResult result() {
    return new ReadResult(fields, List.copyOf(rows), truncated, truncated ? "PREVIEW_LIMIT" : "COMPLETE",
        (System.nanoTime() - started) / 1_000_000);
  }

  public static Object normalize(Object value) {
    if (value instanceof java.sql.Timestamp time) return time.toInstant().toString();
    if (value instanceof java.sql.Date date) return date.toLocalDate().toString();
    if (value instanceof java.util.Date date) return date.toInstant().toString();
    if (value instanceof java.math.BigDecimal || value instanceof java.math.BigInteger) return value.toString();
    if (value instanceof Long number && Math.abs((double) number) > 9_007_199_254_740_991d) return number.toString();
    if (value instanceof byte[] bytes) return Base64.getEncoder().encodeToString(bytes);
    return value;
  }
}
