package com.gmweb.datasource.jdbc;

import com.gmweb.datasource.*;
import com.gmweb.datasource.DataContract.*;
import com.zaxxer.hikari.HikariDataSource;
import java.sql.*;
import java.util.*;
import java.util.stream.Collectors;

final class JdbcSession implements DataConnector.Session {
  /**
   * One read-only uniqueness query of one object. {@code INDEX_KIND} normalizes PRIMARY KEY and UNIQUE; column names
   * and index order come from {@code information_schema}, never from a data row scan.
   */
  private static final String UNIQUE_KEYS_SQL =
      "SELECT INDEX_NAME AS INDEX_NAME,"
          + " CASE WHEN INDEX_NAME = 'PRIMARY' THEN 'PRIMARY' ELSE 'UNIQUE' END AS INDEX_KIND,"
          + " COLUMN_NAME AS COLUMN_NAME, (NULLABLE = 'YES') AS NULLABLE"
          + " FROM information_schema.STATISTICS"
          + " WHERE TABLE_SCHEMA = ? AND TABLE_NAME = ? AND NON_UNIQUE = 0"
          + " ORDER BY INDEX_NAME, SEQ_IN_INDEX";
  private final ConnectorType type;
  private final ConnectionSettings settings;
  private final HikariDataSource pool;
  private final JdbcQueryCompiler compiler;

  JdbcSession(ConnectorType type, ConnectionSettings settings, HikariDataSource pool) {
    this.type = type; this.settings = settings; this.pool = pool; this.compiler = new JdbcQueryCompiler(type);
  }

  @Override public Probe probe() throws Exception {
    long started = System.nanoTime();
    try (Connection connection = pool.getConnection()) {
      boolean extension = type != ConnectorType.TIMESCALEDB;
      if (type == ConnectorType.TIMESCALEDB) {
        try (Statement statement = connection.createStatement()) {
          statement.setQueryTimeout(settings.timeoutSeconds());
          try (ResultSet rows = statement.executeQuery("SELECT extversion FROM pg_extension WHERE extname = 'timescaledb'")) {
            extension = rows.next();
          }
        }
        if (!extension) throw new IllegalArgumentException("目标为 PostgreSQL，但未安装 TimescaleDB 扩展");
      }
      if (type == ConnectorType.CLICKHOUSE) {
        try (Statement statement = connection.createStatement(); ResultSet rows = statement.executeQuery("SELECT getSetting('readonly')")) {
          if (!rows.next() || rows.getInt(1) < 1) throw new IllegalArgumentException("ClickHouse 账号必须启用服务端只读 profile");
        }
      }
      return new Probe(true, "已验证连接与数据库身份", connection.getMetaData().getDatabaseProductVersion(), extension,
          (System.nanoTime() - started) / 1_000_000, "ENDPOINT");
    }
  }

  @Override public List<DataObject> objects() throws Exception {
    List<DataObject> result = new ArrayList<>();
    try (Connection connection = pool.getConnection()) {
      DatabaseMetaData metadata = connection.getMetaData();
      String catalog = type == ConnectorType.TIMESCALEDB ? settings.databaseName() : settings.databaseName();
      String schema = type == ConnectorType.TIMESCALEDB ? "public" : null;
      try (ResultSet rows = metadata.getTables(catalog, schema, "%", new String[]{"TABLE", "VIEW"})) {
        while (rows.next() && result.size() < 1000) {
          String namespace = type == ConnectorType.TIMESCALEDB ? rows.getString("TABLE_SCHEM") : settings.databaseName();
          result.add(new DataObject(namespace, rows.getString("TABLE_NAME"), rows.getString("TABLE_TYPE")));
        }
      }
    }
    return result;
  }

  @Override public List<Field> fields(String namespace, String object) throws Exception {
    String resolved = namespace(namespace);
    if (objects().stream().noneMatch(item -> item.namespace().equals(resolved) && item.name().equals(object)))
      throw new IllegalArgumentException("数据对象不存在或账号无权读取");
    List<Field> result = new ArrayList<>();
    try (Connection connection = pool.getConnection(); Statement statement = connection.createStatement()) {
      statement.setQueryTimeout(settings.timeoutSeconds());
      try (ResultSet rows = statement.executeQuery("SELECT * FROM " + compiler.quoted(resolved) + "." + compiler.quoted(object) + " WHERE 1=0")) {
        ResultSetMetaData metadata = rows.getMetaData();
        if (metadata.getColumnCount() > 1000) throw new IllegalArgumentException("数据对象超过 1000 字段，请使用较小的视图");
        for (int index = 1; index <= metadata.getColumnCount(); index++)
          result.add(new Field(metadata.getColumnLabel(index), valueType(metadata.getColumnType(index)),
              nativeType(type, metadata, index), metadata.isNullable(index) != ResultSetMetaData.columnNoNulls));
      }
    }
    return result;
  }

  @Override public ReadResult read(ReadRequest request) throws Exception {
    return readPreview(request, fields(request.namespace(), request.object()));
  }

  @Override public ReadResult readPreview(ReadRequest request, List<Field> metadata) throws Exception {
    String resolved = namespace(request.namespace());
    JdbcQueryCompiler.Query query = compiler.compile(request, metadata, resolved);
    var aggregation = request.aggregation();
    List<Field> columns = aggregation != null ? aggregation.columns(metadata)
        : request.fields().stream().map(name -> QuerySafety.field(metadata, name)).toList();
    var sourceFields = previewInputs(request, metadata);
    boolean needsProbe = aggregation != null || sourceFields.size() > columns.size();
    ResultCollector result = new ResultCollector(request.limit(), columns);
    try (Connection connection = pool.getConnection()) {
      if (type != ConnectorType.CLICKHOUSE) {
        connection.setReadOnly(true);
        if (needsProbe) {
          // Keep the relation protected from DDL between the input probe and the row query.
          connection.setTransactionIsolation(Connection.TRANSACTION_REPEATABLE_READ);
          connection.setAutoCommit(false);
        }
      }
      if (needsProbe) verifyPreviewInputs(connection, resolved, request.object(), sourceFields);
      readPreviewRows(connection, query, columns, aggregation == null, result);
      // ClickHouse has no transaction that can protect the table definition across both queries.
      if (needsProbe && type == ConnectorType.CLICKHOUSE)
        verifyPreviewInputs(connection, resolved, request.object(), sourceFields);
    }
    return result.result();
  }

  private void readPreviewRows(Connection connection, JdbcQueryCompiler.Query query, List<Field> columns,
      boolean detail, ResultCollector result) throws SQLException {
    try (PreparedStatement statement = detail ? connection.prepareStatement(query.sql())
        : connection.prepareStatement(query.sql(), ResultSet.TYPE_FORWARD_ONLY, ResultSet.CONCUR_READ_ONLY)) {
      statement.setQueryTimeout(settings.timeoutSeconds());
      if (!detail) statement.setFetchSize(200);
      for (int index = 0; index < query.parameters().size(); index++) {
        Object value = query.parameters().get(index);
        if (value instanceof Timestamp timestamp)
          statement.setTimestamp(index + 1, timestamp, Calendar.getInstance(TimeZone.getTimeZone("UTC")));
        else statement.setObject(index + 1, value);
      }
      try (ResultSet rows = statement.executeQuery()) {
        if (detail) verifyPreviewShape(columns, rows.getMetaData());
        while (rows.next()) {
          Map<String, Object> row = new LinkedHashMap<>();
          for (Field field : columns) {
            row.put(field.name(), JdbcValues.read(rows, type, field));
          }
          if (!result.add(row)) break;
        }
      }
    }
  }

  private static List<Field> previewInputs(ReadRequest request, List<Field> metadata) {
    var names = new LinkedHashSet<>(request.fields());
    request.filters().forEach(filter -> names.add(filter.field()));
    if (request.filterGroup() != null) request.filterGroup().leaves().forEach(filter -> names.add(filter.field()));
    request.sort().forEach(sort -> names.add(sort.field()));
    if (request.aggregation() != null) {
      names.addAll(request.aggregation().groups());
      for (var metric : request.aggregation().metrics())
        if (metric.field() != null) names.add(metric.field());
    }
    return names.stream().map(name -> QuerySafety.field(metadata, name)).toList();
  }

  private void verifyPreviewInputs(Connection connection, String namespace, String object, List<Field> sourceFields)
      throws SQLException {
    String projection = sourceFields.stream().map(field -> compiler.quoted(field.name())).collect(Collectors.joining(", "));
    String sql = "SELECT " + projection + " FROM " + compiler.quoted(namespace) + "." + compiler.quoted(object) + " WHERE 1=0";
    try (Statement statement = connection.createStatement()) {
      statement.setQueryTimeout(settings.timeoutSeconds());
      try (ResultSet rows = statement.executeQuery(sql)) {
        verifyPreviewShape(sourceFields, rows.getMetaData());
      }
    }
  }

  private void verifyPreviewShape(List<Field> expected, ResultSetMetaData actual) throws SQLException {
    if (!JdbcResultDescriptor.matches(expected, actual, type))
      throw new SourceReadFailure(SourceReadFailure.Reason.SCHEMA_DRIFT);
  }

  @Override public QueryCursor openCursor(ReadRequest request) throws Exception {
    return openCursor(request, null);
  }

  @Override public QueryCursor openCursor(ReadRequest request, Runnable guard) throws Exception {
    List<Field> metadata = fields(request.namespace(), request.object());
    var query = compiler.stream(request, metadata, namespace(request.namespace()));
    List<Field> columns = request.aggregation() == null ? request.fields().stream().map(name -> QuerySafety.field(metadata, name)).toList() : request.aggregation().columns(metadata);
    return open(query, columns, guard);
  }

  private QueryCursor open(JdbcQueryCompiler.Query query, List<Field> columns, Runnable guard) throws Exception {
    return new JdbcQueryCursor(pool, pool.getConnection(), query, columns,
        type, settings.timeoutSeconds(), null, guard);
  }

  /**
   * H05-VERIFIED-CURSOR-IMPLEMENTATION (design H05 r6 §1.2; R2 fixes GUARD-01/EVIDENCE-01): open
   * one detail SELECT compiled strictly from the frozen {@code compileMetadata} — never from a
   * fresh fields/objects call or a probe query — then verify the real result metadata against the
   * frozen {@code expectedResultFields} before the first row. Before any connection the caller's
   * two evidence lists must already agree with each other and with the SELECT projection
   * ({@link #requireConsistentEvidence}); disagreements are typed INVALID_REQUEST rejections with
   * zero external calls, never post-dispatch drift. Evidence lists are defensively copied so
   * later caller-side mutation cannot touch an open cursor. The request must be a non-aggregate
   * detail without HTTP pagination. A guard refusal keeps the guard exception's identity, message
   * and cause and outranks other failures; the open's typed row-query fact rides suppressed
   * (VerifiedCursorFacts) so the future scheduler never has to infer it. MySQL and TimescaleDB
   * support verified detail reads. TimescaleDB is limited to scalar columns whose metadata
   * is represented by the shared descriptor.
   */
  @Override public QueryCursor openVerifiedCursor(ReadRequest request, List<Field> compileMetadata,
      List<Field> expectedResultFields, Runnable guard) throws Exception {
    if (type != ConnectorType.MYSQL && type != ConnectorType.TIMESCALEDB)
      throw new VerifiedCursorException(VerifiedCursorException.Reason.UNSUPPORTED, false);
    List<Field> compile = frozenColumns(compileMetadata);
    List<Field> expected = frozenColumns(expectedResultFields);
    requireDetail(request);
    requireConsistentEvidence(request, compile, expected);
    if (type == ConnectorType.TIMESCALEDB && expected.stream().anyMatch(column -> !verifiableTimescaleColumn(column)))
      throw new VerifiedCursorException(VerifiedCursorException.Reason.UNSUPPORTED, false);
    JdbcQueryCompiler.Query query;
    try {
      query = compiler.stream(request, compile, namespace(request.namespace()));
    } catch (RuntimeException failure) {
      throw new VerifiedCursorException(VerifiedCursorException.Reason.INVALID_REQUEST, false, failure);
    }
    if (guard != null) {
      try { guard.run(); }
      catch (RuntimeException refusal) {
        VerifiedCursorFacts.attach(refusal, new VerifiedCursorException(
            VerifiedCursorException.Reason.OPEN_FAILED, false));
        throw refusal;
      }
    }
    Connection connection;
    try {
      connection = pool.getConnection();
    } catch (Exception failure) {
      // The upper layer's cancellation/deadline outrank a source failure: recheck the guard on
      // this exit and let a refusal surface with its own identity, the typed dispatch fact riding
      // suppressed for the future scheduler layer.
      VerifiedCursorException open = new VerifiedCursorException(
          VerifiedCursorException.Reason.OPEN_FAILED, false, failure);
      if (guard != null) {
        try { guard.run(); }
        catch (RuntimeException guardFailure) {
          VerifiedCursorFacts.attach(guardFailure, open);
          throw guardFailure;
        }
      }
      throw open;
    }
    return new JdbcQueryCursor(pool, connection, query, expected, type, settings.timeoutSeconds(), expected, guard);
  }

  private static boolean verifiableTimescaleColumn(Field column) {
    if (column.type() == null || column.nativeType() != null) return false;
    return switch (column.type()) {
      case STRING, INTEGER, BOOLEAN, DATE, DATETIME -> true;
      default -> false;
    };
  }

  /**
   * The frozen evidence must be a present, non-empty list of uniquely named fields; the copy
   * isolates an open cursor from later caller-side list mutation. Shape violations are typed
   * rejections, never silent passes.
   */
  private static List<Field> frozenColumns(List<Field> evidence) {
    if (evidence == null || evidence.isEmpty())
      throw new VerifiedCursorException(VerifiedCursorException.Reason.INVALID_REQUEST, false);
    Set<String> names = new HashSet<>();
    for (Field column : evidence)
      if (column == null || column.name() == null || column.name().isBlank() || !names.add(column.name()))
        throw new VerifiedCursorException(VerifiedCursorException.Reason.INVALID_REQUEST, false);
    return List.copyOf(evidence);
  }

  /**
   * R2 EVIDENCE-01 + R3 EVIDENCE-02: before any connection, the caller's own two frozen lists must
   * already agree with each other and with the SELECT that is about to be compiled. The expected
   * names must equal the ordered SELECT projection exactly (same count, same order), and every
   * expected field must have a same-named compile field — compile covers every projected column —
   * matching it on ValueType, nativeType — null and empty string strictly distinct — and nullable.
   * An expected column with no compile counterpart is a typed INVALID_REQUEST like every other
   * shape violation: never a bare NullPointerException, never a silently patched SELECT.
   * Self-contradictory or malformed evidence is a typed INVALID_REQUEST with zero external calls
   * and zero row queries, never a post-dispatch SCHEMA_DRIFT. Predicate columns that exist only
   * in compile (unprojected, possibly without a logical mapping) are legal and never force a
   * full-column SELECT, so this never degenerates into requiring compile == expected.
   */
  private static void requireConsistentEvidence(ReadRequest request, List<Field> compile, List<Field> expected) {
    List<String> projection = request.fields();
    if (projection == null || projection.size() != expected.size()) throw invalid();
    Map<String, Field> compileByName = new HashMap<>();
    for (Field column : compile) compileByName.put(column.name(), column);
    for (int index = 0; index < expected.size(); index++) {
      Field column = expected.get(index);
      if (!Objects.equals(projection.get(index), column.name())) throw invalid();
      Field compileColumn = compileByName.get(column.name());
      if (compileColumn == null
          || compileColumn.type() != column.type()
          || !Objects.equals(compileColumn.nativeType(), column.nativeType())
          || compileColumn.nullable() != column.nullable())
        throw invalid();
    }
  }

  private static VerifiedCursorException invalid() {
    return new VerifiedCursorException(VerifiedCursorException.Reason.INVALID_REQUEST, false);
  }

  /** Verified opens are detail reads: no aggregation and no registered HTTP page protocol. */
  private static void requireDetail(ReadRequest request) {
    if (request == null || request.aggregation() != null || request.httpPagination() != null
        || request.httpOffsetPagination() != null || request.httpCursorPagination() != null)
      throw new VerifiedCursorException(VerifiedCursorException.Reason.INVALID_REQUEST, false);
  }

  /**
   * H05-MULTI-TARGET-READ-ORDERED / R1 (design r6 §1.2/§3.2): one bounded, read-only uniqueness query of this
   * object. MySQL is the only connector that proves it here; every other JDBC type answers {@code null} - a missing
   * evidence, which the ORDERED describe stage refuses before any row query instead of guessing a key. The query is
   * handed to the driver as one prepared statement, never string-concatenated and never walks data rows; a missing
   * physical object is the same "no evidence" answer as an object without a unique constraint. Column order follows
   * {@code SEQ_IN_INDEX}; the admission rule compares the column set, and the nullability of each member is reported
   * so a nullable constraint member can never prove a stable key.
   */
  @Override public List<UniqueKeyEvidence> uniqueKeys(String namespace, String object) throws Exception {
    if (type != ConnectorType.MYSQL) return null;
    String resolved = namespace(namespace);
    try (Connection connection = pool.getConnection();
        PreparedStatement statement = connection.prepareStatement(UNIQUE_KEYS_SQL)) {
      statement.setQueryTimeout(settings.timeoutSeconds());
      statement.setString(1, resolved);
      statement.setString(2, object);
      Map<String, List<UniqueKeyEvidence.Column>> byIndex = new LinkedHashMap<>();
      Map<String, UniqueKeyEvidence.Kind> kinds = new HashMap<>();
      try (ResultSet rows = statement.executeQuery()) {
        while (rows.next()) {
          String index = rows.getString("INDEX_NAME");
          UniqueKeyEvidence.Kind kind = UniqueKeyEvidence.Kind.of(rows.getString("INDEX_KIND"));
          if (index == null || kind == null) continue;
          byIndex.computeIfAbsent(index, key -> new ArrayList<>())
              .add(new UniqueKeyEvidence.Column(rows.getString("COLUMN_NAME"), rows.getBoolean("NULLABLE")));
          kinds.put(index, kind);
        }
      }
      List<UniqueKeyEvidence> evidence = new ArrayList<>();
      for (Map.Entry<String, List<UniqueKeyEvidence.Column>> entry : byIndex.entrySet())
        evidence.add(new UniqueKeyEvidence(entry.getKey(), kinds.get(entry.getKey()), entry.getValue()));
      return List.copyOf(evidence);
    }
  }

  private String namespace(String namespace) {
    String allowed = type == ConnectorType.TIMESCALEDB ? "public" : settings.databaseName();
    if (namespace != null && !namespace.isBlank() && !allowed.equals(namespace))
      throw new IllegalArgumentException("该连接未开放请求的数据库或 schema");
    return allowed;
  }

  static ValueType valueType(int type) {
    return switch (type) {
      case Types.TINYINT, Types.SMALLINT, Types.INTEGER, Types.BIGINT -> ValueType.INTEGER;
      case Types.NUMERIC, Types.DECIMAL, Types.FLOAT, Types.REAL, Types.DOUBLE -> ValueType.DECIMAL;
      case Types.BOOLEAN, Types.BIT -> ValueType.BOOLEAN;
      case Types.DATE -> ValueType.DATE;
      case Types.TIMESTAMP, Types.TIMESTAMP_WITH_TIMEZONE -> ValueType.DATETIME;
      case Types.ARRAY -> ValueType.ARRAY;
      default -> ValueType.STRING;
    };
  }

  /**
   * H04-MYSQL-NUMERIC-READ / C-1: MySQL-only native type descriptor for the numeric read rules.
   * DECIMAL/NUMERIC becomes DECIMAL(p,s) from getPrecision/getScale; an unsigned BIGINT becomes
   * BIGINT UNSIGNED. Everything else — FLOAT/REAL/DOUBLE, signed BIGINT, all other connectors —
   * stays null (legacy channel). Metadata only; never part of query compilation or stamping.
   * Shared verbatim with the verified cursor's result descriptor so describe evidence and actual
   * results are mapped by exactly one rule set.
   */
  static String nativeType(ConnectorType type, ResultSetMetaData metadata, int index) throws SQLException {
    if (type != ConnectorType.MYSQL) return null;
    int columnType = metadata.getColumnType(index);
    if (columnType == Types.NUMERIC || columnType == Types.DECIMAL)
      return "DECIMAL(" + metadata.getPrecision(index) + "," + metadata.getScale(index) + ")";
    if (columnType == Types.BIGINT && !metadata.isSigned(index)) return "BIGINT UNSIGNED";
    return null;
  }
  @Override public void close() { pool.close(); }
}
