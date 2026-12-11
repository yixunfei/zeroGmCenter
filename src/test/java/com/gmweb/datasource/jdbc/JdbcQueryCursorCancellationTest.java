package com.gmweb.datasource.jdbc;

import com.gmweb.datasource.ConnectorType;
import com.zaxxer.hikari.HikariDataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.postgresql.PGConnection;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class JdbcQueryCursorCancellationTest {
  private static final String SQL = "SELECT id FROM public.fixture";

  private final HikariDataSource pool = mock(HikariDataSource.class);
  private final Connection connection = mock(Connection.class);
  private final PreparedStatement statement = mock(PreparedStatement.class);
  private final ResultSet rows = mock(ResultSet.class);

  @Test void closingTimescaleCursorCancelsBlockedFetchBeforeReleasingItsConnection() throws Exception {
    var postgres = mock(PGConnection.class);
    var fetching = new CountDownLatch(1);
    var cancelled = new CountDownLatch(1);
    when(connection.unwrap(PGConnection.class)).thenReturn(postgres);
    when(rows.next()).thenAnswer(invocation -> {
      fetching.countDown();
      if (!cancelled.await(5, TimeUnit.SECONDS)) throw new SQLException("Fetch was left waiting");
      throw new SQLException("Fetch cancelled", "57014");
    });
    doAnswer(invocation -> {
      cancelled.countDown();
      return null;
    }).when(postgres).cancelQuery();
    JdbcQueryCursor cursor = open(ConnectorType.TIMESCALEDB);
    var reader = Executors.newSingleThreadExecutor();
    try {
      var result = reader.submit(cursor::next);
      assertThat(fetching.await(5, TimeUnit.SECONDS)).isTrue();
      cursor.close();
      assertThatThrownBy(() -> result.get(5, TimeUnit.SECONDS))
          .isInstanceOf(ExecutionException.class).hasCauseInstanceOf(SQLException.class);
      cursor.close();
      assertThat(cursor.next()).isNull();
      var order = inOrder(postgres, rows, statement, connection);
      order.verify(postgres).cancelQuery();
      order.verify(rows).close();
      order.verify(statement).close();
      order.verify(connection).rollback();
      order.verify(connection).close();
      verify(statement, never()).cancel();
      verify(rows).next();
    } finally {
      cancelled.countDown();
      reader.shutdownNow();
      cursor.close();
    }
  }

  @Test void closingAnIdleTimescaleCursorDoesNotSendAnOutOfBandCancel() throws Exception {
    try (var cursor = open(ConnectorType.TIMESCALEDB)) {
      assertThat(cursor.next()).isNull();
    }
    verify(connection, never()).unwrap(PGConnection.class);
    verify(statement).cancel();
    verify(connection).close();
  }

  @Test void closingClickHouseCursorEvictsTheCheckoutBeforeWaitingForTheRead() throws Exception {
    var fetching = new CountDownLatch(1);
    var disconnected = new CountDownLatch(1);
    when(rows.next()).thenAnswer(invocation -> {
      fetching.countDown();
      if (!disconnected.await(5, TimeUnit.SECONDS)) throw new SQLException("Read was left waiting");
      throw new SQLException("Response closed");
    });
    doAnswer(invocation -> {
      disconnected.countDown();
      return null;
    }).when(pool).evictConnection(connection);
    JdbcQueryCursor cursor = open(ConnectorType.CLICKHOUSE);
    var reader = Executors.newSingleThreadExecutor();
    try {
      var result = reader.submit(cursor::next);
      assertThat(fetching.await(5, TimeUnit.SECONDS)).isTrue();
      cursor.close();
      assertThatThrownBy(() -> result.get(5, TimeUnit.SECONDS)).hasCauseInstanceOf(SQLException.class);
      var order = inOrder(statement, pool, rows, connection);
      order.verify(statement).cancel();
      order.verify(pool).evictConnection(connection);
      order.verify(rows).close();
      order.verify(connection).close();
    } finally {
      disconnected.countDown();
      reader.shutdownNow();
      cursor.close();
    }
  }

  @Test void anExhaustedClickHouseCursorReturnsItsConnectionToThePool() throws Exception {
    try (var cursor = open(ConnectorType.CLICKHOUSE)) {
      assertThat(cursor.next()).isNull();
    }
    verify(pool, never()).evictConnection(connection);
    verify(connection).close();
  }

  @Test void closingMySqlCursorAbortsItsFetchAndDiscardsTheCheckout() throws Exception {
    var fetching = new CountDownLatch(1);
    var aborted = new CountDownLatch(1);
    when(rows.next()).thenAnswer(invocation -> {
      fetching.countDown();
      if (!aborted.await(5, TimeUnit.SECONDS)) throw new SQLException("Fetch was left waiting");
      throw new SQLException("Connection aborted");
    });
    doAnswer(invocation -> {
      invocation.getArgument(0, Executor.class).execute(aborted::countDown);
      return null;
    }).when(connection).abort(any(Executor.class));
    JdbcQueryCursor cursor = open(ConnectorType.MYSQL);
    var reader = Executors.newSingleThreadExecutor();
    try {
      var result = reader.submit(cursor::next);
      assertThat(fetching.await(5, TimeUnit.SECONDS)).isTrue();
      cursor.close();
      assertThatThrownBy(() -> result.get(5, TimeUnit.SECONDS)).hasCauseInstanceOf(SQLException.class);
      var order = inOrder(connection, pool, rows);
      order.verify(connection).abort(any(Executor.class));
      order.verify(pool).evictConnection(connection);
      order.verify(rows).close();
      order.verify(connection).close();
      verify(statement, never()).cancel();
    } finally {
      aborted.countDown();
      reader.shutdownNow();
      cursor.close();
    }
  }

  private JdbcQueryCursor open(ConnectorType type) throws Exception {
    when(connection.prepareStatement(SQL, ResultSet.TYPE_FORWARD_ONLY, ResultSet.CONCUR_READ_ONLY))
        .thenReturn(statement);
    when(statement.executeQuery()).thenReturn(rows);
    when(connection.getAutoCommit()).thenReturn(type == ConnectorType.CLICKHOUSE);
    return new JdbcQueryCursor(pool, connection, new JdbcQueryCompiler.Query(SQL, List.of()), List.of(), type, 8);
  }
}
