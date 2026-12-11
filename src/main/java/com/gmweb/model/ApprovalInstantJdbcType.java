package com.gmweb.model;

import java.sql.CallableStatement;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Types;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import org.hibernate.dialect.Dialect;
import org.hibernate.dialect.MySQLDialect;
import org.hibernate.type.descriptor.ValueBinder;
import org.hibernate.type.descriptor.ValueExtractor;
import org.hibernate.type.descriptor.WrapperOptions;
import org.hibernate.type.descriptor.java.JavaType;
import org.hibernate.type.descriptor.jdbc.BasicBinder;
import org.hibernate.type.descriptor.jdbc.BasicExtractor;
import org.hibernate.type.descriptor.jdbc.OffsetDateTimeJdbcType;

/** Maps legacy approval TIMESTAMP columns using each physical MySQL session's zone. */
public final class ApprovalInstantJdbcType extends OffsetDateTimeJdbcType {
  @Override
  public int getDdlTypeCode() {
    return Types.TIMESTAMP;
  }

  @Override
  public <X> ValueBinder<X> getBinder(JavaType<X> javaType) {
    return new BasicBinder<>(javaType, this) {
      @Override
      protected void doBind(PreparedStatement statement, X value, int index, WrapperOptions options)
          throws SQLException {
        if (value == null || !isMysql(options)) {
          if (value == null) statement.setNull(index, Types.TIMESTAMP);
          else statement.setObject(index, offset(value, options), Types.TIMESTAMP_WITH_TIMEZONE);
        } else {
          statement.setObject(index, local(value, statement.getConnection(), options), Types.TIMESTAMP);
        }
      }

      @Override
      protected void doBind(CallableStatement statement, X value, String name, WrapperOptions options)
          throws SQLException {
        if (value == null || !isMysql(options)) {
          if (value == null) statement.setNull(name, Types.TIMESTAMP);
          else statement.setObject(name, offset(value, options), Types.TIMESTAMP_WITH_TIMEZONE);
        } else {
          statement.setObject(name, local(value, statement.getConnection(), options), Types.TIMESTAMP);
        }
      }
    };
  }

  @Override
  public <X> ValueExtractor<X> getExtractor(JavaType<X> javaType) {
    return new BasicExtractor<>(javaType, this) {
      @Override
      protected X doExtract(ResultSet resultSet, int index, WrapperOptions options) throws SQLException {
        if (!isMysql(options)) return instant(resultSet.getObject(index, OffsetDateTime.class), options);
        return instant(resultSet.getObject(index, LocalDateTime.class),
            resultSet.getStatement().getConnection(), options);
      }

      @Override
      protected X doExtract(CallableStatement statement, int index, WrapperOptions options)
          throws SQLException {
        if (!isMysql(options)) return instant(statement.getObject(index, OffsetDateTime.class), options);
        return instant(statement.getObject(index, LocalDateTime.class), statement.getConnection(), options);
      }

      @Override
      protected X doExtract(CallableStatement statement, String name, WrapperOptions options)
          throws SQLException {
        if (!isMysql(options)) return instant(statement.getObject(name, OffsetDateTime.class), options);
        return instant(statement.getObject(name, LocalDateTime.class), statement.getConnection(), options);
      }
    };
  }

  /** Decode a legacy JDBC projection using its physical connection's actual session zone. */
  public Instant read(ResultSet rs, String column, Dialect dialect) throws SQLException {
    if (!(dialect instanceof MySQLDialect)) {
      OffsetDateTime value = rs.getObject(column, OffsetDateTime.class);
      return value == null ? null : value.toInstant();
    }
    LocalDateTime wall = rs.getObject(column, LocalDateTime.class);
    return wall == null ? null : wall.atZone(sessionZone(rs.getStatement().getConnection())).toInstant();
  }

  private static LocalDateTime local(Object value, Connection connection, WrapperOptions options)
      throws SQLException {
    return LocalDateTime.ofInstant((Instant) value, sessionZone(connection));
  }

  private static OffsetDateTime offset(Object value, WrapperOptions options) {
    return ((Instant) value).atOffset(java.time.ZoneOffset.UTC);
  }

  @SuppressWarnings("unchecked")
  private static <X> X instant(LocalDateTime wall, Connection connection, WrapperOptions options)
      throws SQLException {
    Instant value = wall == null ? null : wall.atZone(sessionZone(connection)).toInstant();
    return (X) value;
  }

  @SuppressWarnings("unchecked")
  private static <X> X instant(OffsetDateTime value, WrapperOptions options) {
    return (X) (value == null ? null : value.toInstant());
  }

  /** Validate the physical writer before a decision or claim can mutate business state. */
  public void requireSupportedSession(Connection connection) throws SQLException {
    sessionZone(connection);
  }

  public static ZoneId sessionZone(Connection connection) throws SQLException {
    String zoneName;
    try (Statement statement = connection.createStatement();
        ResultSet result = statement.executeQuery("SELECT @@session.time_zone,@@global.system_time_zone")) {
      if (!result.next()) throw new SQLException("Cannot read MySQL session time zone");
      String sessionZone = result.getString(1);
      zoneName = "SYSTEM".equalsIgnoreCase(sessionZone) ? result.getString(2) : sessionZone;
    }
    try {
      ZoneId zone = ZoneId.of(zoneName);
      if (!zone.getRules().isFixedOffset()) {
        throw new SQLException("Unsupported MySQL session time zone: " + zoneName
            + " (resolved " + zone.getId()
            + "); a fixed offset is required because named-zone overlaps are ambiguous");
      }
      return zone;
    } catch (RuntimeException failure) {
      throw new SQLException("Unsupported MySQL session time zone: " + zoneName, failure);
    }
  }

  private static boolean isMysql(WrapperOptions options) {
    return options != null && options.getSessionFactory().getJdbcServices().getDialect() instanceof MySQLDialect;
  }
}
