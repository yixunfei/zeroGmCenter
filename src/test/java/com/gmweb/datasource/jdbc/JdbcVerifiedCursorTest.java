package com.gmweb.datasource.jdbc;

import com.gmweb.datasource.Aggregation;
import com.gmweb.datasource.ConnectorType;
import com.gmweb.datasource.ConnectionSettings;
import com.gmweb.datasource.DataContract.Field;
import com.gmweb.datasource.QueryCursor;
import com.gmweb.datasource.SourceReadFailure;
import com.gmweb.datasource.DataContract.Filter;
import com.gmweb.datasource.DataContract.Operator;
import com.gmweb.datasource.DataContract.ReadRequest;
import com.gmweb.datasource.DataContract.Sort;
import com.gmweb.datasource.DataContract.ValueType;
import com.gmweb.datasource.VerifiedCursorException;
import com.gmweb.datasource.VerifiedCursorException.Reason;
import com.zaxxer.hikari.HikariDataSource;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Types;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.mockito.InOrder;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * H05-VERIFIED-CURSOR-IMPLEMENTATION: controlled-JDBC contract of the verified open. All cases
 * run on stubs, so they prove the connector logic — compile from frozen metadata only, one row
 * query, descriptor verification before the first row, guard priority and resource ownership —
 * and never a real database. The real Connector/J evidence lives in
 * MySQLVerifiedCursorIntegrationTest.
 */
class JdbcVerifiedCursorTest {
  static final String DRIFT_MESSAGE = "目标物理结构已变化，结果不完整";
  static final String REQUEST_MESSAGE = "多目标读取请求证据不完整或不一致";
  static final String OPEN_MESSAGE = "其中一个目标读取失败，结果不完整";

  static final Field ID = new Field("id", ValueType.INTEGER, null, false);
  static final Field AMOUNT = new Field("amount", ValueType.DECIMAL, "DECIMAL(12,4)", true);
  static final Field VIEWS = new Field("views", ValueType.INTEGER, "BIGINT UNSIGNED", true);
  static final Field NOTE = new Field("note", ValueType.STRING, null, true);
  static final Field REGION = new Field("region", ValueType.STRING, null, false);
  static final List<Field> COMPILE = List.of(ID, AMOUNT, VIEWS, NOTE, REGION);
  static final List<Field> EXPECTED = List.of(ID, AMOUNT, VIEWS, NOTE);

  /** One stubbed physical column exactly as Connector/J would describe it. */
  record ColumnSpec(String label, int type, Integer precision, Integer scale, Boolean signed, boolean nullable) {
    static ColumnSpec of(String label, int type, boolean nullable) { return new ColumnSpec(label, type, null, null, null, nullable); }
  }
  static final ColumnSpec ID_C = new ColumnSpec("id", Types.BIGINT, null, null, true, false);
  static final ColumnSpec AMOUNT_C = new ColumnSpec("amount", Types.DECIMAL, 12, 4, true, true);
  static final ColumnSpec VIEWS_C = new ColumnSpec("views", Types.BIGINT, null, null, false, true);
  static final ColumnSpec NOTE_C = new ColumnSpec("note", Types.VARCHAR, null, null, true, true);

  static final class GuardRefused extends RuntimeException {
    GuardRefused(String message) { super(message); }
    GuardRefused(String message, Throwable cause) { super(message, cause); }
  }

  private HikariDataSource pool;
  private Connection connection;
  private PreparedStatement statement;
  private ResultSet rows;
  private JdbcSession session;
  private String capturedSql;

  @BeforeEach void setUp() throws SQLException {
    pool = mock(HikariDataSource.class);
    connection = mock(Connection.class);
    statement = mock(PreparedStatement.class);
    rows = mock(ResultSet.class);
    ConnectionSettings settings = mock(ConnectionSettings.class);
    when(settings.databaseName()).thenReturn("db");
    when(settings.timeoutSeconds()).thenReturn(5);
    session = spy(new JdbcSession(ConnectorType.MYSQL, settings, pool));
    when(pool.getConnection()).thenReturn(connection);
    when(connection.prepareStatement(anyString(), anyInt(), anyInt())).thenAnswer(invocation -> {
      capturedSql = invocation.getArgument(0);
      return statement;
    });
    when(statement.executeQuery()).thenReturn(rows);
  }

  @Test void previewWithFreshlyInspectedFieldsDispatchesOneBoundedQueryWithoutRepeatingInspection() throws Exception {
    var request = new ReadRequest("db", "players", List.of(ID.name()), List.of(), List.of(), 1);
    when(connection.prepareStatement(anyString())).thenReturn(statement);
    stubActualMetadata(ID_C);

    var result = session.readPreview(request, List.of(ID));

    assertThat(result.rows()).isEmpty();
    verify(session, never()).fields("db", "players");
    verify(pool).getConnection();
    verify(connection).prepareStatement("SELECT `id` FROM `db`.`players` LIMIT 2");
    verify(statement).executeQuery();
    verify(connection).close();
  }

  @Test void detailPreviewRejectsChangedMetadataBeforeReadingAnyRow() throws Exception {
    var request = new ReadRequest("db", "players", List.of(ID.name()), List.of(), List.of(), 1);
    when(connection.prepareStatement(anyString())).thenReturn(statement);
    stubActualMetadata(ColumnSpec.of(ID.name(), Types.VARCHAR, false));

    assertThatThrownBy(() -> session.readPreview(request, List.of(ID)))
        .isInstanceOfSatisfying(SourceReadFailure.class, failure ->
            assertThat(failure.reason()).isEqualTo(SourceReadFailure.Reason.SCHEMA_DRIFT));

    verify(rows, never()).next();
    verify(rows).close();
    verify(statement).close();
    verify(connection).close();
  }

  private void stubActualMetadata(ColumnSpec... specs) throws SQLException {
    var metadata = actualMetadata(specs);
    when(rows.getMetaData()).thenReturn(metadata);
  }

  private ResultSetMetaData actualMetadata(ColumnSpec... specs) throws SQLException {
    ResultSetMetaData metadata = mock(ResultSetMetaData.class);
    when(metadata.getColumnCount()).thenReturn(specs.length);
    for (int index = 1; index <= specs.length; index++) {
      ColumnSpec spec = specs[index - 1];
      when(metadata.getColumnLabel(index)).thenReturn(spec.label());
      when(metadata.getColumnType(index)).thenReturn(spec.type());
      if (spec.precision() != null) when(metadata.getPrecision(index)).thenReturn(spec.precision());
      if (spec.scale() != null) when(metadata.getScale(index)).thenReturn(spec.scale());
      if (spec.signed() != null) when(metadata.isSigned(index)).thenReturn(spec.signed());
      when(metadata.isNullable(index))
          .thenReturn(spec.nullable() ? ResultSetMetaData.columnNullable : ResultSetMetaData.columnNoNulls);
    }
    return metadata;
  }

  private static ReadRequest request(List<String> fields, List<Filter> filters, List<Sort> sort) {
    return new ReadRequest("db", "cursor_probe", fields, filters, sort, 50);
  }

  private static final ReadRequest DETAIL =
      request(List.of("id", "amount", "views", "note"), List.of(new Filter("region", Operator.EQ, "r1")), List.of());
  /** The caller explicitly adds the hidden sort column to the SELECT projection (design §1.2). */
  private static final ReadRequest HIDDEN_SORT =
      request(List.of("id", "amount", "views", "note"), List.of(new Filter("region", Operator.EQ, "r1")),
          List.of(new Sort("note", false)));

  @Test void aggregatePreviewBoundsSourceOutputButContinuousReadKeepsAllGroups() throws Exception {
    doReturn(COMPILE).when(session).fields("db", "cursor_probe");
    var inspection = mock(Statement.class);
    var empty = mock(ResultSet.class);
    var metadata = actualMetadata(ColumnSpec.of("region", Types.VARCHAR, false));
    when(connection.createStatement()).thenReturn(inspection);
    when(inspection.executeQuery("SELECT `region` FROM `db`.`cursor_probe` WHERE 1=0")).thenReturn(empty);
    when(empty.getMetaData()).thenReturn(metadata);
    var aggregation = new Aggregation(List.of("region"),
        List.of(new Aggregation.Metric(Aggregation.Operation.COUNT_ROWS, null)));
    var request = new ReadRequest("db", "cursor_probe", List.of("region"), List.of(), List.of(), 1, aggregation);
    session.read(request);
    assertThat(capturedSql).endsWith("GROUP BY `region` ORDER BY `region` LIMIT 2");
    try (var cursor = session.openCursor(request)) {
      assertThat(capturedSql).endsWith("GROUP BY `region` ORDER BY `region`");
    }
    verify(inspection).close();
    verify(empty, never()).next();
  }

  @Test void ordinaryCursorRefusesDispatchAfterCancellationDuringConnectionWait() throws Exception {
    doReturn(COMPILE).when(session).fields("db", "cursor_probe");
    var refusal = new GuardRefused("cancelled");
    var cancelled = new AtomicBoolean();
    when(pool.getConnection()).thenAnswer(call -> {
      cancelled.set(true);
      return connection;
    });

    assertThatThrownBy(() -> session.openCursor(DETAIL, () -> {
      if (cancelled.get()) throw refusal;
    })).isSameAs(refusal);
    verify(statement, never()).executeQuery();
    verify(statement).close();
    verify(connection).close();
  }

  // A — legal detail open: compile from frozen evidence only, one row query, no next during verify.

  @Test void verifiedOpenCompilesOnceVerifiesThenReadsAndCloses() throws Exception {
    stubActualMetadata(ID_C, AMOUNT_C, VIEWS_C, NOTE_C);
    when(rows.next()).thenReturn(true, false);
    when(rows.getObject("id")).thenReturn(1L);
    when(rows.getObject("amount")).thenReturn(new BigDecimal("12.5000"));
    when(rows.getObject("views")).thenReturn(new BigInteger("18446744073709551615"));
    when(rows.getObject("note")).thenReturn(null);

    QueryCursor cursor = session.openVerifiedCursor(HIDDEN_SORT, COMPILE, EXPECTED, null);

    verify(session, never()).fields(any(), any());
    verify(session, never()).objects();
    verify(pool, times(1)).getConnection();
    verify(statement, times(1)).executeQuery();
    assertThat(capturedSql)
        .startsWith("SELECT `id`, `amount`, `views`, `note` FROM `db`.`cursor_probe`")
        .contains("WHERE `region` = ?")
        .contains("ORDER BY `note` ASC");
    verify(statement).setObject(1, "r1");
    verify(rows, never()).next(); // verification happens strictly before the first row

    var row = cursor.next();
    assertThat(row)
        .containsEntry("id", 1L)
        .containsEntry("amount", "12.5000")
        .containsEntry("views", "18446744073709551615")
        .containsEntry("note", null)
        .hasSize(4); // hidden sort column still delivered through the frozen expectation
    assertThat(cursor.next()).isNull();
    verify(rows, times(2)).next();
    cursor.close();
    verify(connection, times(1)).close();
  }

  // B — descriptor drift per dimension; also the same-evidence and predicate-only contrasts.

  static List<Object[]> driftCases() throws SQLException {
    return List.of(
        new Object[]{"columnCount", new ColumnSpec[]{ID_C, AMOUNT_C, VIEWS_C}},
        new Object[]{"order", new ColumnSpec[]{ID_C, VIEWS_C, AMOUNT_C, NOTE_C}},
        new Object[]{"name", new ColumnSpec[]{ID_C, new ColumnSpec("amount2", Types.DECIMAL, 12, 4, true, true), VIEWS_C, NOTE_C}},
        new Object[]{"valueType", new ColumnSpec[]{ID_C, ColumnSpec.of("amount", Types.INTEGER, true), VIEWS_C, NOTE_C}},
        new Object[]{"decimalScale", new ColumnSpec[]{ID_C, new ColumnSpec("amount", Types.DECIMAL, 12, 5, true, true), VIEWS_C, NOTE_C}},
        new Object[]{"signedness", new ColumnSpec[]{ID_C, AMOUNT_C, new ColumnSpec("views", Types.BIGINT, null, null, true, true), NOTE_C}},
        new Object[]{"nullable", new ColumnSpec[]{new ColumnSpec("id", Types.BIGINT, null, null, true, true), AMOUNT_C, VIEWS_C, NOTE_C}});
  }

  @ParameterizedTest(name = "drift-{0}")
  @MethodSource("driftCases")
  void descriptorDriftRejectsBeforeFirstRowAndReleasesEverything(String dimension, ColumnSpec[] actual) throws Exception {
    stubActualMetadata(actual);
    List<Field> expected = new java.util.ArrayList<>(EXPECTED);

    assertThatThrownBy(() -> session.openVerifiedCursor(DETAIL, COMPILE, expected, null))
        .isInstanceOfSatisfying(VerifiedCursorException.class, failure -> {
          assertThat(failure.reason()).isEqualTo(Reason.SCHEMA_DRIFT);
          assertThat(failure.code()).isEqualTo("MULTI_TARGET_SCHEMA_DRIFT");
          assertThat(failure.rowQueryDispatched()).isTrue();
          assertThat(failure.getMessage()).isEqualTo(DRIFT_MESSAGE);
        });

    verify(statement, times(1)).executeQuery();
    verify(rows, never()).next();
    verify(rows, times(1)).close();
    verify(statement, times(1)).close();
    verify(connection, times(1)).close();
    assertThat(DRIFT_MESSAGE).doesNotContain("amount").doesNotContain("SELECT").doesNotContain("cursor_probe");
  }

  @Test void emptyStringNativeTypeNeverEqualsNullNativeType() throws Exception {
    stubActualMetadata(ID_C, AMOUNT_C, VIEWS_C, NOTE_C);
    // R2 modeling fix: compile AND expected consistently carry "" for note (the caller's frozen
    // evidence agrees with itself), while the real driver descriptor stays null — a genuine
    // SCHEMA_DRIFT, not an input rejection. The null-vs-empty comparison stays one-dimensional.
    Field noteEmpty = new Field("note", ValueType.STRING, "", true);
    List<Field> compile = List.of(ID, AMOUNT, VIEWS, noteEmpty, REGION);
    List<Field> expected = List.of(ID, AMOUNT, VIEWS, noteEmpty);

    assertThatThrownBy(() -> session.openVerifiedCursor(DETAIL, compile, expected, null))
        .isInstanceOfSatisfying(VerifiedCursorException.class, failure -> {
          assertThat(failure.reason()).isEqualTo(Reason.SCHEMA_DRIFT);
          assertThat(failure.getMessage()).isEqualTo(DRIFT_MESSAGE);
        });
    verify(rows, never()).next();
  }

  @Test void sameEvidenceOpensAndPredicateOnlyColumnStaysOutsideComparison() throws Exception {
    stubActualMetadata(ID_C, AMOUNT_C, VIEWS_C, NOTE_C);
    // region exists only in compile metadata and the filter; the result set never returns it.
    QueryCursor cursor = session.openVerifiedCursor(DETAIL, COMPILE, EXPECTED, null);
    verify(statement, times(1)).executeQuery();
    verify(rows, never()).next();
    cursor.close();
  }

  // C — failure-phase accounting: 0 or exactly 1 dispatched row query, never a retry.

  @Test void invalidShapesRejectBeforeAnyExternalCall() throws Exception {
    ReadRequest aggregate = new ReadRequest("db", "cursor_probe", List.of("id"), List.of(), List.of(), 50,
        new com.gmweb.datasource.Aggregation(List.of(), List.of()));
    ReadRequest paged = new ReadRequest("db", "cursor_probe", List.of("id"), List.of(), List.of(), 50, null,
        new com.gmweb.datasource.DataContract.HttpPagination("items", "hasNext", null, "page", "pageSize", 10, 1, 1, 1024, 1000));
    List<Object[]> cases = List.of(
        new Object[]{"nullCompile", DETAIL, null, EXPECTED},
        new Object[]{"emptyCompile", DETAIL, List.of(), EXPECTED},
        new Object[]{"duplicateCompile", DETAIL, List.of(ID, ID, AMOUNT, VIEWS, NOTE, REGION), EXPECTED},
        new Object[]{"nullExpected", DETAIL, COMPILE, null},
        new Object[]{"duplicateExpected", DETAIL, COMPILE, List.of(ID, ID)},
        new Object[]{"expectedMissingFromCompile", DETAIL, List.of(ID, AMOUNT, VIEWS, NOTE), EXPECTED},
        new Object[]{"projectionNotCoveredByExpected", request(List.of("id", "amount", "views", "note", "region"), List.of(), List.of()), COMPILE, EXPECTED},
        new Object[]{"aggregateRequest", aggregate, COMPILE, EXPECTED},
        new Object[]{"httpPagedRequest", paged, COMPILE, EXPECTED},
        // R2 EVIDENCE-01: the caller's own evidence must already agree with itself and with the
        // SELECT about to be compiled — rejected before any connection, never post-dispatch drift.
        new Object[]{"expectedTypeDisagreesWithCompile", DETAIL,
            List.of(new Field("id", ValueType.STRING, null, false), AMOUNT, VIEWS, NOTE, REGION), EXPECTED},
        new Object[]{"expectedNullableDisagreesWithCompile", DETAIL, COMPILE,
            List.of(new Field("id", ValueType.INTEGER, null, true), AMOUNT, VIEWS, NOTE)},
        new Object[]{"expectedNativeTypeDisagreesWithCompile", DETAIL, COMPILE,
            List.of(ID, AMOUNT, new Field("views", ValueType.INTEGER, null, true), NOTE)},
        new Object[]{"expectedOrderDiffersFromProjection", DETAIL, COMPILE, List.of(AMOUNT, ID, VIEWS, NOTE)},
        new Object[]{"expectedBeyondProjection", request(List.of("id"), List.of(), List.of()), COMPILE, List.of(ID, NOTE)},
        new Object[]{"nullProjection", new ReadRequest("db", "cursor_probe", null, List.of(), List.of(), 50), COMPILE, EXPECTED});
    for (Object[] testCase : cases) {
      assertThatThrownBy(() -> session.openVerifiedCursor((ReadRequest) testCase[1],
              (List<Field>) testCase[2], (List<Field>) testCase[3], null))
          .as(String.valueOf(testCase[0]))
          .isInstanceOfSatisfying(VerifiedCursorException.class, failure -> {
            assertThat(failure.reason()).isEqualTo(Reason.INVALID_REQUEST);
            assertThat(failure.rowQueryDispatched()).isFalse();
            assertThat(failure.getMessage()).isEqualTo(REQUEST_MESSAGE);
          });
    }
    verify(pool, never()).getConnection();
    verify(statement, never()).executeQuery();
    verify(session, never()).fields(any(), any());
  }

  /**
   * R3 EVIDENCE-02: a projected/expected column with no same-named compile field is a typed input
   * rejection — compile must cover every expected column — before any connection; never a bare
   * NullPointerException and never a silently patched SELECT. The compile list here still carries
   * the predicate-only region, so the failure is purely the expected-not-in-compile direction and
   * the predicate-only contrast above (sameEvidenceOpensAndPredicateOnlyColumnStaysOutsideComparison)
   * keeps proving compile may exceed expected.
   */
  @Test void expectedColumnAbsentFromCompileRejectsBeforeAnyExternalCall() throws Exception {
    List<Field> compileWithoutNote = List.of(ID, AMOUNT, VIEWS, REGION);
    assertThatThrownBy(() -> session.openVerifiedCursor(DETAIL, compileWithoutNote, EXPECTED, null))
        .isInstanceOfSatisfying(VerifiedCursorException.class, failure -> {
          assertThat(failure.reason()).isEqualTo(Reason.INVALID_REQUEST);
          assertThat(failure.rowQueryDispatched()).isFalse();
          assertThat(failure.getMessage()).isEqualTo(REQUEST_MESSAGE);
        });
    verify(pool, never()).getConnection();
    verify(statement, never()).executeQuery();
    verify(session, never()).fields(any(), any());
  }

  @Test void compileFailureStaysBeforeConnectionAndKeepsFixedMessage() throws Exception {
    ReadRequest unknownField = request(List.of("id"), List.of(new Filter("ghost", Operator.EQ, "x")), List.of());
    assertThatThrownBy(() -> session.openVerifiedCursor(unknownField, COMPILE, List.of(ID), null))
        .isInstanceOfSatisfying(VerifiedCursorException.class, failure -> {
          assertThat(failure.reason()).isEqualTo(Reason.INVALID_REQUEST);
          assertThat(failure.rowQueryDispatched()).isFalse();
          assertThat(failure.getMessage()).isEqualTo(REQUEST_MESSAGE);
        });
    verify(pool, never()).getConnection();
    verify(statement, never()).executeQuery();
  }

  @Test void connectionFailureCountsZeroRowQueries() throws SQLException {
    when(pool.getConnection()).thenThrow(new SQLException("pool down"));
    assertThatThrownBy(() -> session.openVerifiedCursor(DETAIL, COMPILE, EXPECTED, null))
        .isInstanceOfSatisfying(VerifiedCursorException.class, failure -> {
          assertThat(failure.reason()).isEqualTo(Reason.OPEN_FAILED);
          assertThat(failure.rowQueryDispatched()).isFalse();
          assertThat(failure.getMessage()).isEqualTo(OPEN_MESSAGE);
        });
    verify(statement, never()).executeQuery();
  }

  @Test void prepareFailureCountsZeroRowQueriesAndReleasesConnection() throws SQLException {
    when(connection.prepareStatement(anyString(), anyInt(), anyInt())).thenThrow(new SQLException("prepare failed"));
    assertThatThrownBy(() -> session.openVerifiedCursor(DETAIL, COMPILE, EXPECTED, null))
        .isInstanceOfSatisfying(VerifiedCursorException.class, failure -> {
          assertThat(failure.reason()).isEqualTo(Reason.OPEN_FAILED);
          assertThat(failure.rowQueryDispatched()).isFalse();
        });
    verify(statement, never()).executeQuery();
    verify(connection, times(1)).close();
  }

  @Test void dispatchFailureCountsExactlyOneRowQueryAndNeverRetries() throws SQLException {
    when(statement.executeQuery()).thenThrow(new SQLException("dispatch failed"));
    assertThatThrownBy(() -> session.openVerifiedCursor(DETAIL, COMPILE, EXPECTED, null))
        .isInstanceOfSatisfying(VerifiedCursorException.class, failure -> {
          assertThat(failure.reason()).isEqualTo(Reason.DISPATCH_FAILED);
          assertThat(failure.rowQueryDispatched()).isTrue();
          assertThat(failure.getMessage()).isEqualTo(OPEN_MESSAGE);
        });
    verify(statement, times(1)).executeQuery();
    verify(rows, never()).close(); // the ResultSet was never acquired when the dispatch itself failed
    verify(statement, times(1)).close();
    verify(connection, times(1)).close();
  }

  @Test void metadataReadFailureCountsExactlyOneRowQuery() throws SQLException {
    when(rows.getMetaData()).thenThrow(new SQLException("metadata unavailable"));
    assertThatThrownBy(() -> session.openVerifiedCursor(DETAIL, COMPILE, EXPECTED, null))
        .isInstanceOfSatisfying(VerifiedCursorException.class, failure -> {
          assertThat(failure.reason()).isEqualTo(Reason.DISPATCH_FAILED);
          assertThat(failure.rowQueryDispatched()).isTrue();
        });
    verify(statement, times(1)).executeQuery();
    verify(rows, never()).next();
  }

  // D — guard: before connection, during flight via real state change, and priority over failures.

  @Test void guardRefusalBeforeOpenCostsZeroConnectionsAndQueries() throws Exception {
    assertThatThrownBy(() -> session.openVerifiedCursor(DETAIL, COMPILE, EXPECTED,
        () -> { throw new GuardRefused("cancelled"); }))
        .isInstanceOf(GuardRefused.class);
    verify(pool, never()).getConnection();
    verify(statement, never()).executeQuery();
  }

  @Test void inFlightCancellationRefusesDeliveryAndReleasesResources() throws SQLException {
    AtomicBoolean cancelled = new AtomicBoolean(false);
    doAnswer(invocation -> { cancelled.set(true); return rows; }).when(statement).executeQuery();
    assertThatThrownBy(() -> session.openVerifiedCursor(DETAIL, COMPILE, EXPECTED,
        () -> { if (cancelled.get()) throw new GuardRefused("cancelled"); }))
        .isInstanceOf(GuardRefused.class);
    verify(statement, times(1)).executeQuery();
    verify(rows, times(1)).close();
    verify(statement, times(1)).close();
    verify(connection, times(1)).close();
    verify(rows, never()).next();
  }

  @Test void cancellationOutranksSimultaneousSourceFailure() throws SQLException {
    AtomicBoolean cancelled = new AtomicBoolean(false);
    when(statement.executeQuery()).thenAnswer(invocation -> { cancelled.set(true); throw new SQLException("boom"); });
    assertThatThrownBy(() -> session.openVerifiedCursor(DETAIL, COMPILE, EXPECTED,
        () -> { if (cancelled.get()) throw new GuardRefused("cancelled"); }))
        .isInstanceOfSatisfying(GuardRefused.class, guard -> {
          // R2 GUARD-01: the guard's cancellation semantics stay the thrown exception itself;
          // the primary failure (with its dispatch fact) rides the typed suppressed channel.
          assertThat(guard.getCause()).isNull();
          assertThat(guard.getSuppressed()).singleElement()
              .isInstanceOfSatisfying(VerifiedCursorException.class, fact -> {
                assertThat(fact.reason()).isEqualTo(Reason.DISPATCH_FAILED);
                assertThat(fact.rowQueryDispatched()).isTrue();
              });
        });
    verify(statement, times(1)).executeQuery();
    verify(connection, times(1)).close();
  }

  /** D — in-flight guard state changes at the real JDBC interaction points, never a throw-count. */

  @Test void cancellationDuringConnectionAcquisitionRefusesDeliveryAndKeepsZeroQueries() throws Exception {
    stubActualMetadata(ID_C, AMOUNT_C, VIEWS_C, NOTE_C);
    AtomicBoolean cancelled = new AtomicBoolean(false);
    GuardRefused refusal = new GuardRefused("cancelled");
    when(pool.getConnection()).thenAnswer(invocation -> { cancelled.set(true); return connection; });
    assertThatThrownBy(() -> session.openVerifiedCursor(DETAIL, COMPILE, EXPECTED,
        () -> { if (cancelled.get()) throw refusal; }))
        .isSameAs(refusal); // guard identity, message and cause untouched
    assertThat(refusal.getCause()).isNull();
    assertThat(refusal.getSuppressed()).singleElement()
        .isInstanceOfSatisfying(VerifiedCursorException.class,
            fact -> assertThat(fact.rowQueryDispatched()).isFalse());
    verify(statement, never()).executeQuery();
    verify(statement, times(1)).close();
    verify(connection, times(1)).close(); // only what was actually acquired is released
    verify(rows, never()).next();
  }

  @Test void deadlineExpiredDuringConnectionFailureKeepsGuardPriorityAndTypedFact() throws Exception {
    AtomicBoolean expired = new AtomicBoolean(false);
    GuardRefused refusal = new GuardRefused("deadline");
    when(pool.getConnection()).thenAnswer(invocation -> { expired.set(true); throw new SQLException("pool down"); });
    assertThatThrownBy(() -> session.openVerifiedCursor(DETAIL, COMPILE, EXPECTED,
        () -> { if (expired.get()) throw refusal; }))
        .isSameAs(refusal);
    assertThat(refusal.getCause()).isNull();
    assertThat(refusal.getSuppressed()).singleElement()
        .isInstanceOfSatisfying(VerifiedCursorException.class, fact -> {
          assertThat(fact.reason()).isEqualTo(Reason.OPEN_FAILED);
          assertThat(fact.rowQueryDispatched()).isFalse();
        });
    verify(statement, never()).executeQuery();
    verify(connection, never()).close(); // never acquired — nothing owned to release
  }

  @Test void deadlineExpiryDuringExecuteQueryRejectsDeliveryAfterExactlyOneDispatch() throws Exception {
    stubActualMetadata(ID_C, AMOUNT_C, VIEWS_C, NOTE_C);
    AtomicBoolean expired = new AtomicBoolean(false);
    GuardRefused refusal = new GuardRefused("deadline");
    doAnswer(invocation -> { expired.set(true); return rows; }).when(statement).executeQuery();
    assertThatThrownBy(() -> session.openVerifiedCursor(DETAIL, COMPILE, EXPECTED,
        () -> { if (expired.get()) throw refusal; }))
        .isSameAs(refusal);
    assertThat(refusal.getSuppressed()).singleElement()
        .isInstanceOfSatisfying(VerifiedCursorException.class, fact -> {
          assertThat(fact.reason()).isEqualTo(Reason.DISPATCH_FAILED);
          assertThat(fact.rowQueryDispatched()).isTrue();
        });
    verify(statement, times(1)).executeQuery();
    verify(rows, times(1)).close();
    verify(statement, times(1)).close();
    verify(connection, times(1)).close();
    verify(rows, never()).next();
  }

  /** D — guard exception shapes: own cause, explicit null cause, existing cause, reused instance. */

  @Test void guardRefusalShapesKeepIdentityAndTheTypedDispatchFact() throws Exception {
    stubActualMetadata(ID_C, AMOUNT_C, VIEWS_C, NOTE_C);
    record Shape(String name, GuardRefused refusal) {}
    List<Shape> shapes = List.of(
        new Shape("noCause", new GuardRefused("cancelled")),
        new Shape("explicitNullCause", new GuardRefused("cancelled", (Throwable) null)),
        new Shape("existingCause", new GuardRefused("cancelled", new IllegalStateException("downstream"))));
    for (Shape shape : shapes) {
      AtomicBoolean cancelled = new AtomicBoolean(false);
      doAnswer(invocation -> { cancelled.set(true); return rows; }).when(statement).executeQuery();
      Throwable originalCause = shape.refusal().getCause();
      assertThatThrownBy(() -> session.openVerifiedCursor(DETAIL, COMPILE, EXPECTED,
          () -> { if (cancelled.get()) throw shape.refusal(); }))
          .as(shape.name())
          .isSameAs(shape.refusal()); // no re-wrap, no initCause — the guard refusal itself surfaces
      assertThat(shape.refusal().getCause()).as(shape.name() + " cause untouched")
          .isSameAs(originalCause); // null stays null, an existing cause is never overwritten
      assertThat(shape.refusal().getSuppressed()).as(shape.name() + " typed fact")
          .singleElement()
          .isInstanceOfSatisfying(VerifiedCursorException.class,
              fact -> assertThat(fact.rowQueryDispatched()).isTrue());
    }
    verify(rows, never()).next();
  }

  @Test void reusedGuardExceptionAcrossOpensKeepsIdentityAndCarriesEachOpenFact() throws Exception {
    stubActualMetadata(ID_C, AMOUNT_C, VIEWS_C, NOTE_C);
    GuardRefused shared = new GuardRefused("cancelled");
    AtomicBoolean cancelled = new AtomicBoolean(false);
    doAnswer(invocation -> { cancelled.set(true); throw new SQLException("source down"); })
        .when(statement).executeQuery();
    Runnable guard = () -> { if (cancelled.get()) throw shared; };
    // Open #1: the dispatch fails after executeQuery, so its fact says one dispatched row query.
    assertThatThrownBy(() -> session.openVerifiedCursor(DETAIL, COMPILE, EXPECTED, guard)).isSameAs(shared);
    assertThat(shared.getSuppressed()).hasSize(1);
    // Open #2 with the same shared guard instance: the flag is still set, so the guard refuses at
    // the earliest checkpoint — before the connection — and its own fact says zero row queries.
    assertThatThrownBy(() -> session.openVerifiedCursor(DETAIL, COMPILE, EXPECTED, guard)).isSameAs(shared);
    assertThat(shared.getCause()).isNull();
    assertThat(shared.getSuppressed()).hasSize(2);
    assertThat(shared.getSuppressed()[0])
        .isInstanceOfSatisfying(VerifiedCursorException.class,
            fact -> assertThat(fact.rowQueryDispatched()).isTrue());
    assertThat(shared.getSuppressed()[1])
        .isInstanceOfSatisfying(VerifiedCursorException.class,
            fact -> assertThat(fact.rowQueryDispatched()).isFalse());
    verify(statement, times(1)).executeQuery(); // open #2 never dispatched, nothing retried
  }

  // E — ownership: close once, idempotent repeat, failure cleanup and safe fixed messages.

  @Test void closeReleasesExactlyOnceAndRepeatsAreNoOps() throws Exception {
    stubActualMetadata(ID_C, AMOUNT_C, VIEWS_C, NOTE_C);
    QueryCursor cursor = session.openVerifiedCursor(DETAIL, COMPILE, EXPECTED, null);
    cursor.close();
    cursor.close();
    InOrder order = inOrder(rows, statement, connection);
    order.verify(rows).close();
    order.verify(statement).close();
    order.verify(connection).close();
    verify(rows, times(1)).close();
    verify(statement, times(1)).close();
    verify(connection, times(1)).close();
  }

  @Test void closingFailureNeverMasksDriftNorSkipsTheRemainingResources() throws SQLException {
    stubActualMetadata(ID_C, new ColumnSpec("amount", Types.DECIMAL, 12, 5, true, true), VIEWS_C, NOTE_C);
    doThrow(new SQLException("close boom")).when(rows).close();
    assertThatThrownBy(() -> session.openVerifiedCursor(DETAIL, COMPILE, EXPECTED, null))
        .isInstanceOfSatisfying(VerifiedCursorException.class, failure -> {
          assertThat(failure.reason()).isEqualTo(Reason.SCHEMA_DRIFT);
          assertThat(failure.getMessage()).isEqualTo(DRIFT_MESSAGE);
        });
    verify(statement, times(1)).close();
    verify(connection, times(1)).close();
  }

  @Test void ordinarySqlFailureIsNeverReportedAsDrift() throws SQLException {
    when(statement.executeQuery()).thenThrow(new SQLException("syntax error"));
    assertThatThrownBy(() -> session.openVerifiedCursor(DETAIL, COMPILE, EXPECTED, null))
        .isInstanceOfSatisfying(VerifiedCursorException.class, failure -> {
          assertThat(failure.reason()).isNotEqualTo(Reason.SCHEMA_DRIFT);
          assertThat(failure.code()).isNull();
          assertThat(failure.getMessage()).isEqualTo(OPEN_MESSAGE).doesNotContain("syntax");
        });
  }
}
