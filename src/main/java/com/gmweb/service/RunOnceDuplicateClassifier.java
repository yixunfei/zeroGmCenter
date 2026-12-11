package com.gmweb.service;

import java.sql.SQLException;
import java.sql.SQLIntegrityConstraintViolationException;
import java.util.regex.Pattern;
import org.hibernate.exception.ConstraintViolationException;

/** Fail closed; invoked only for marker INSERT failures, never audit or commit errors. */
final class RunOnceDuplicateClassifier {
  private RunOnceDuplicateClassifier() {}
  private static final Pattern MYSQL_KEY = Pattern.compile("(?s).* for key '(?:scheduled_run_once_events\\.)?uq_sched_run_once'$");
  private static final Pattern H2_KEY = Pattern.compile("(?is).*\\b(?:PUBLIC\\.)?UQ_SCHED_RUN_ONCE_INDEX_[A-Z0-9]+ ON PUBLIC\\.SCHEDULED_RUN_ONCE_EVENTS\\(.*");

  static boolean matches(Throwable failure) {
    for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
      if (!(cause instanceof ConstraintViolationException violation)) continue;
      SQLException sql = violation.getSQLException();
      if (sql instanceof SQLIntegrityConstraintViolationException
          && sql.getErrorCode() == 1062 && "23000".equals(sql.getSQLState())) {
        return sql.getClass().getName().equals("java.sql.SQLIntegrityConstraintViolationException")
            && MYSQL_KEY.matcher(sql.getMessage()).matches();
      }
      if (sql != null && sql.getClass().getName().equals("org.h2.jdbc.JdbcSQLIntegrityConstraintViolationException")
          && sql.getErrorCode() == 23505 && "23505".equals(sql.getSQLState())) {
        return H2_KEY.matcher(sql.getMessage()).matches();
      }
    }
    return false;
  }
}
