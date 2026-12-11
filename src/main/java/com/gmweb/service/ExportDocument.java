package com.gmweb.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.stream.Collectors;

/** Serializes the same selected, masked rows consistently for CSV and JSON downloads. */
final class ExportDocument {
  private ExportDocument() {}

  static String format(String value) {
    String format = value == null || value.isBlank() ? "CSV" : value.toUpperCase(Locale.ROOT);
    if (!Set.of("CSV", "JSON").contains(format))
      throw new IllegalArgumentException("Unsupported export format");
    return format;
  }

  static String contentType(String format) {
    return "JSON".equals(format) ? "application/json" : "text/csv";
  }

  static byte[] encode(
      String format, List<String> columns, List<Map<String, Object>> rows, String watermark) {
    if ("JSON".equals(format)) {
      try {
        return new ObjectMapper()
            .findAndRegisterModules()
            .writeValueAsBytes(Map.of("columns", columns, "rows", rows, "watermark", watermark));
      } catch (Exception e) {
        throw new IllegalArgumentException("Export is not serializable", e);
      }
    }
    StringBuilder csv = new StringBuilder("# watermark=" + watermark + "\r\n");
    csv.append(columns.stream().map(ExportDocument::cell).collect(Collectors.joining(",")))
        .append("\r\n");
    for (Map<String, Object> row : rows) {
      csv.append(
              columns.stream()
                  .map(column -> cell(row.get(column)))
                  .collect(Collectors.joining(",")))
          .append("\r\n");
    }
    return csv.toString().getBytes(StandardCharsets.UTF_8);
  }

  private static String cell(Object value) {
    String text = Objects.toString(value, "");
    String trimmed = text.stripLeading();
    if ((!trimmed.isEmpty() && "=+-@".indexOf(trimmed.charAt(0)) >= 0)
        || text.startsWith("\t")
        || text.startsWith("\r")) text = "'" + text;
    return "\"" + text.replace("\"", "\"\"") + "\"";
  }
}
