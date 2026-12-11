package com.gmweb.datasource.jdbc;

import com.gmweb.datasource.ConnectorType;
import com.gmweb.datasource.DataContract.Field;
import com.gmweb.datasource.VerifiedCursorException;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * H05-VERIFIED-CURSOR-IMPLEMENTATION: descriptor extraction and verification of one verified
 * open (design H05 r6 §1.2 b/c). Extraction reuses the exact valueType/nativeType/nullable rules
 * of {@link JdbcSession} — one single type mapping for describe evidence and actual results, so
 * a MySQL {@code DECIMAL(p,s)} scale or {@code BIGINT UNSIGNED} signedness never compares
 * differently on the two sides and a null nativeType is never guessed into DECIMAL. Verification
 * runs on the real {@link ResultSetMetaData} before the first row: column count, order, label
 * name, ValueType, nativeType (null and empty string strictly distinct) and nullability. Any
 * mismatch is the stable sanitized {@code MULTI_TARGET_SCHEMA_DRIFT} with the row query counted
 * as dispatched; the message never carries SQL, physical objects, fields, values or credentials.
 */
final class JdbcResultDescriptor {
  private JdbcResultDescriptor() {}

  /** Extracts the actual result descriptor with the shared describe-time rules. */
  static List<Field> extract(ResultSetMetaData metadata, ConnectorType type) throws SQLException {
    List<Field> columns = new ArrayList<>();
    for (int index = 1; index <= metadata.getColumnCount(); index++)
      columns.add(new Field(metadata.getColumnLabel(index), JdbcSession.valueType(metadata.getColumnType(index)),
          JdbcSession.nativeType(type, metadata, index),
          metadata.isNullable(index) != ResultSetMetaData.columnNoNulls));
    return List.copyOf(columns);
  }

  /** Rejects any per-dimension mismatch before the first row; predicate-only columns never reach here. */
  static void verify(List<Field> expected, ResultSetMetaData actual, ConnectorType type) throws SQLException {
    if (!matches(expected, actual, type)) throw drift();
  }

  static boolean matches(List<Field> expected, ResultSetMetaData actual, ConnectorType type) throws SQLException {
    List<Field> described = extract(actual, type);
    if (described.size() != expected.size()) return false;
    for (int index = 0; index < expected.size(); index++) {
      Field anticipated = expected.get(index);
      Field current = described.get(index);
      if (!anticipated.name().equals(current.name())
          || anticipated.type() != current.type()
          || !Objects.equals(anticipated.nativeType(), current.nativeType())
          || anticipated.nullable() != current.nullable()) return false;
    }
    return true;
  }

  private static VerifiedCursorException drift() {
    return new VerifiedCursorException(VerifiedCursorException.Reason.SCHEMA_DRIFT, true);
  }
}
