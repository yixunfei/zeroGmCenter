package com.gmweb.service;

import org.springframework.jdbc.core.ConnectionCallback;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import java.util.Locale;

/** Date expressions for the two databases supported by the application. */
@Component
public class AnalyticsSql {
  private final boolean mysql;

  public AnalyticsSql(JdbcTemplate jdbc) {
    mysql = Boolean.TRUE.equals(jdbc.execute((ConnectionCallback<Boolean>) connection ->
        connection.getMetaData().getDatabaseProductName().equalsIgnoreCase("MySQL")));
  }

  public String bucket(String granularity, String column) {
    String value = granularity == null ? "day" : granularity.toLowerCase(Locale.ROOT);
    return switch (value) {
      case "day" -> "CAST(" + column + " AS DATE)";
      case "hour" -> mysql ? "DATE_FORMAT(" + column + ", '%Y-%m-%d %H:00:00')"
          : "FORMATDATETIME(" + column + ", 'yyyy-MM-dd HH:00:00')";
      case "week" -> mysql ? "DATE_SUB(CAST(" + column + " AS DATE), INTERVAL DAYOFWEEK(" + column + ")-1 DAY)"
          : "CAST(DATEADD('DAY', 1 - DAY_OF_WEEK(" + column + "), " + column + ") AS DATE)";
      case "month" -> mysql ? "DATE_FORMAT(" + column + ", '%Y-%m-01')"
          : "FORMATDATETIME(" + column + ", 'yyyy-MM-01')";
      default -> throw new IllegalArgumentException("granularity must be hour, day, week, or month");
    };
  }

  public String daysBetween(String start, String end) {
    return mysql ? "DATEDIFF(" + end + ", " + start + ")" : "DATEDIFF('DAY', " + start + ", " + end + ")";
  }
}
