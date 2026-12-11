package com.gmweb.datasource.jdbc;

import com.gmweb.datasource.*;
import com.gmweb.datasource.DataContract.*;
import com.zaxxer.hikari.HikariDataSource;
import java.sql.*;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.ReentrantLock;
import org.postgresql.PGConnection;

final class JdbcQueryCursor implements QueryCursor {
  private final HikariDataSource pool;
  private final Connection connection;
  private final PreparedStatement statement;
  private final ResultSet result;
  private final List<Field> fields;
  private final ConnectorType type;
  private final AtomicBoolean closed = new AtomicBoolean();
  private final ReentrantLock rowAccess = new ReentrantLock();

  JdbcQueryCursor(HikariDataSource pool, Connection connection, JdbcQueryCompiler.Query query, List<Field> fields,
      ConnectorType type, int timeout) throws Exception {
    this(pool, connection, query, fields, type, timeout, null, null);
  }

  /**
   * Verified variant (H05-VERIFIED-CURSOR-IMPLEMENTATION, design §1.2): runs the guard before the
   * single row-query dispatch and again before the cursor is handed over, dispatches at most one
   * {@code executeQuery} without internal retries and compares the real result metadata with the
   * frozen expected fields before the first row. Any construction failure releases every acquired
   * resource (cursor, statement, connection) even when one close throws, rechecks the guard so
   * cancellation/deadline semantics outrank the primary failure, and reports the failure as a
   * typed {@link VerifiedCursorException} that never disguises an ordinary SQL failure as drift.
   */
  JdbcQueryCursor(HikariDataSource pool, Connection connection, JdbcQueryCompiler.Query query, List<Field> fields,
      ConnectorType type, int timeout, List<Field> verifiedAgainst, Runnable guard) throws Exception {
    this.pool = pool;
    this.connection = connection; this.fields = fields; this.type = type;
    PreparedStatement prepared = null;
    ResultSet rows = null;
    boolean dispatched = false;
    // Set only while a guard refusal is the in-flight failure, so the catch rethrows the caller's
    // own exception untouched instead of wrapping it as an open/dispatch failure.
    boolean guardExit = false;
    try {
      if (type != ConnectorType.CLICKHOUSE) {
        connection.setReadOnly(true);
        connection.setTransactionIsolation(Connection.TRANSACTION_REPEATABLE_READ);
        connection.setAutoCommit(false);
      }
      prepared = connection.prepareStatement(query.sql(), ResultSet.TYPE_FORWARD_ONLY, ResultSet.CONCUR_READ_ONLY);
      prepared.setQueryTimeout(timeout);
      prepared.setFetchSize(200);
      for (int i = 0; i < query.parameters().size(); i++) {
        Object value = query.parameters().get(i);
        if (value instanceof Timestamp timestamp) prepared.setTimestamp(i + 1, timestamp, Calendar.getInstance(TimeZone.getTimeZone("UTC")));
        else prepared.setObject(i + 1, value);
      }
      guardExit = true;
      if (guard != null) guard.run();
      guardExit = false;
      // The dispatch fact is the call itself: once executeQuery was issued it counts as
      // dispatched whether it returned, threw or the metadata read afterwards failed.
      try {
        rows = prepared.executeQuery();
      } finally {
        dispatched = true;
      }
      if (verifiedAgainst != null) JdbcResultDescriptor.verify(verifiedAgainst, rows.getMetaData(), type);
      guardExit = true;
      if (guard != null && verifiedAgainst != null) guard.run();
      guardExit = false;
      result = rows; statement = prepared;
    } catch (Exception failure) {
      release(rows, prepared, connection);
      if (guardExit) {
        // The guard's own refusal: identity, message and cause stay untouched; the open's typed
        // dispatch fact rides suppressed so the future scheduler always reads the true fact.
        if (verifiedAgainst != null)
          VerifiedCursorFacts.attach(failure, new VerifiedCursorException(
              dispatched ? VerifiedCursorException.Reason.DISPATCH_FAILED
                  : VerifiedCursorException.Reason.OPEN_FAILED, dispatched));
        throw failure;
      }
      VerifiedCursorException primary = wrap(failure, dispatched);
      if (guard != null && verifiedAgainst != null) {
        try { guard.run(); }
        catch (RuntimeException guardFailure) {
          VerifiedCursorFacts.attach(guardFailure, primary);
          throw guardFailure;
        }
      }
      throw primary;
    }
  }

  /** Cursor, then statement, then connection; a close failure never masks or stops the rest. */
  private static void release(ResultSet rows, PreparedStatement prepared, Connection connection) {
    try { if (rows != null) rows.close(); } catch (Exception ignored) {}
    try { if (prepared != null) prepared.close(); } catch (Exception ignored) {}
    try { connection.close(); } catch (Exception ignored) {}
  }

  private static VerifiedCursorException wrap(Exception failure, boolean dispatched) {
    if (failure instanceof VerifiedCursorException typed) return typed;
    return new VerifiedCursorException(dispatched ? VerifiedCursorException.Reason.DISPATCH_FAILED
        : VerifiedCursorException.Reason.OPEN_FAILED, dispatched, failure);
  }
  @Override public List<Field> fields() { return fields; }
  @Override public String consistency() {
    return type == ConnectorType.CLICKHOUSE ? "单次 ClickHouse 查询结果流；不承诺跨表事务快照" : "单条只读查询、可重复读事务内连续游标；快照语义受存储引擎约束";
  }
  @Override public Map<String, Object> next() throws Exception {
    rowAccess.lock();
    try {
      if (closed.get() || !result.next()) return null;
      Map<String, Object> row = new LinkedHashMap<>();
      for (Field field : fields) {
        row.put(field.name(), JdbcValues.read(result, type, field));
      }
      return row;
    } finally {
      rowAccess.unlock();
    }
  }
  @Override public void close() throws Exception {
    if (!closed.compareAndSet(false, true)) return;
    boolean idle = rowAccess.tryLock();
    try {
      if (type == ConnectorType.TIMESCALEDB && !idle) {
        // PostgreSQL fetches later portal rows outside the statement's active execution state.
        connection.unwrap(PGConnection.class).cancelQuery();
      } else if (type == ConnectorType.MYSQL && !idle) {
        // Connector/J has finished executing the statement when a cursor fetch reads the socket.
        connection.abort(Runnable::run);
      } else {
        statement.cancel();
      }
    } catch (Exception ignored) {}
    if (!idle) {
      if (type == ConnectorType.CLICKHOUSE || type == ConnectorType.MYSQL) {
        // Eviction closes the ClickHouse HTTP transport and keeps aborted MySQL checkouts out of the pool.
        try { pool.evictConnection(connection); } catch (RuntimeException ignored) {}
      }
      rowAccess.lock();
    }
    try {
      try { result.close(); } finally {
        try { statement.close(); } finally {
          try { if (!connection.getAutoCommit()) connection.rollback(); } finally { connection.close(); }
        }
      }
    } finally {
      rowAccess.unlock();
    }
  }
}
