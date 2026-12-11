package com.gmweb.datasource.jdbc;

import com.gmweb.datasource.ConnectorType;
import com.gmweb.datasource.DataContract.Field;
import com.gmweb.datasource.DataContract.ValueType;
import com.gmweb.datasource.ResultCollector;
import java.math.BigDecimal;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.util.Calendar;
import java.util.TimeZone;

/**
 * H04-MYSQL-NUMERIC-READ / C-3 — the single connector-side value normalization used by every
 * JDBC read path (preview read, continuous cursor, aggregation cursor and full CSV export).
 *
 * <p>Only MySQL columns whose discovered nativeType starts with {@code DECIMAL(} need a rule
 * beyond the legacy channel: Connector/J returns DECIMAL as {@link BigDecimal}, whose
 * {@code toString()} prints scientific notation once the scale reaches 7 (0.0000001 becomes
 * 1E-7), breaking the agreed plain-text scale contract. Those values become
 * {@code toPlainString()} text.
 *
 * <p>Everything else passes {@link ResultCollector#normalize} unchanged: FLOAT/REAL/DOUBLE
 * columns (nativeType null although ValueType maps them onto DECIMAL), non-MySQL connectors,
 * BigInteger and signed Long values. The decision must never be made on ValueType.DECIMAL alone.
 */
final class JdbcValues {
  private JdbcValues() {}

  static Object read(ResultSet rows, ConnectorType type, Field field) throws SQLException {
    if (field.type() != ValueType.DATETIME) return normalize(type, rows.getObject(field.name()), field);
    if (type == ConnectorType.CLICKHOUSE) {
      // The timestamp getter applies the calendar to the column's wall time. Read its offset.
      OffsetDateTime timestamp = rows.getObject(field.name(), OffsetDateTime.class);
      return timestamp == null ? null : timestamp.toInstant().toString();
    }
    return normalize(type, rows.getTimestamp(field.name(), Calendar.getInstance(TimeZone.getTimeZone("UTC"))), field);
  }

  static Object normalize(ConnectorType type, Object value, Field field) {
    if (type == ConnectorType.MYSQL && value instanceof BigDecimal decimal
        && field.nativeType() != null && field.nativeType().startsWith("DECIMAL("))
      return decimal.toPlainString();
    return ResultCollector.normalize(value);
  }
}
