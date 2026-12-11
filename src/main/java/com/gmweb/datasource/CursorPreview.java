package com.gmweb.datasource;

import com.gmweb.datasource.DataContract.*;
import java.util.List;

public final class CursorPreview {
  private CursorPreview() {}
  public static ReadResult read(QueryCursor cursor, int limit) throws Exception {
    try (cursor) {
      var request = new ReadRequest("", "result", cursor.fields().stream().map(Field::name).toList(), List.of(), List.of(), limit);
      var collector = new ResultCollector(request, cursor.fields());
      java.util.Map<String, Object> row;
      while ((row = cursor.next()) != null) if (!collector.add(row)) break;
      return collector.result();
    }
  }
}
