package com.gmweb.queryexecution;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.gmweb.datasource.ConnectorType;
import com.gmweb.datasource.Aggregation;
import com.gmweb.datasource.ConnectionForm;
import com.gmweb.datasource.ConnectionSettings;
import com.gmweb.datasource.DataContract.Field;
import com.gmweb.datasource.DataContract.Filter;
import com.gmweb.datasource.DataContract.Operator;
import com.gmweb.datasource.DataContract.Sort;
import com.gmweb.datasource.DataContract.ValueType;
import com.gmweb.model.Game;
import com.gmweb.model.User;
import com.gmweb.questions.QuestionContract;
import com.gmweb.queryexecution.approval.ApprovalState;
import com.gmweb.repo.GameRepository;
import com.gmweb.repo.UserRepository;
import com.gmweb.routing.RoutingContract.*;
import com.gmweb.routing.ScopePolicy;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.sql.*;
import java.util.*;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.boot.test.autoconfigure.web.servlet.MockMvcPrint;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;

/**
 * H04-MYSQL-NUMERIC-READ-D01: real Connector/J + service/API serialization evidence for the
 * four read paths (preview read, continuous cursor, aggregation cursor via openCursor/next,
 * and full DatasetJobRunner CSV export) against the exclusive MySQL fixture schema prepared
 * by scripts/data-platform/h04-mysql-numeric-fixture.mjs. Missing environment fails loudly.
 */
@SpringBootTest(properties = {
    "spring.datasource.url=jdbc:h2:mem:mysql-numeric-read;MODE=MySQL;DB_CLOSE_DELAY=-1",
    "app.auth.rate-limit=1000",
    "app.worker.scheduling.enabled=false",
    "app.data-platform.worker.enabled=false",
    "app.platform.query.approval-approved-ttl-seconds=900",
    "app.data-platform.export.max-rows=500",
    "app.data-platform.export.daily-rows=600",
    "app.data-platform.export.max-bytes=1048576"})
@AutoConfigureMockMvc(print = MockMvcPrint.NONE)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
@org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable(named = "GM_H04_NUMERIC_MYSQL", matches = ".+")
class MySQLNumericReadIntegrationTest {
  static final String EXPORT_DIRECTORY = "h04-numeric-exports-" + UUID.randomUUID();
  static final List<String> SLICE_FIELDS =
      List.of("id", "dec7", "dec6", "big_signed", "big_unsigned", "flt", "dbl", "note");
  static final List<String> PLAYERS_FIELDS =
      List.of("id", "game_key", "server_id", "name", "amount_dec", "uint_big", "big_signed");

  @Autowired MockMvc mvc;
  @Autowired ObjectMapper json;
  @Autowired UserRepository users;
  @Autowired GameRepository games;
  @Autowired PasswordEncoder encoder;
  @Autowired DatasetJobRepository jobs;
  @Autowired DatasetJobRunner runner;
  @Autowired ExportArtifacts artifacts;

  @DynamicPropertySource
  static void properties(DynamicPropertyRegistry registry) throws Exception {
    Path exports = exportDirectory();
    Files.createDirectories(exports);
    registry.add("app.data-platform.export.directory", exports::toString);
    byte[] key = new byte[32];
    new SecureRandom().nextBytes(key);
    registry.add("app.data-platform.encryption-key", () -> Base64.getEncoder().encodeToString(key));
  }

  private static Path exportDirectory() {
    return Path.of(System.getenv("GM_H04_NUMERIC_MYSQL")).toAbsolutePath().getParent().resolve(EXPORT_DIRECTORY);
  }

  String admin, reviewer;
  long game, connectionId, sliceDataset, playersDataset;
  JsonNode connection;
  String jdbcUrl, readerUser, readerPassword;
  JsonNode p2StreamRows, sliceStreamRows;

  @BeforeAll
  void setupRealMysqlFixture() throws Exception {
    Path connectionFile = Path.of(System.getenv("GM_H04_NUMERIC_MYSQL"));
    assertThat(Files.exists(connectionFile))
        .as("缺少 MySQL 夹具环境：先运行 node scripts/data-platform/h04-mysql-numeric-fixture.mjs prepare")
        .isTrue();
    connection = json.readTree(Files.readString(connectionFile));
    readerUser = connection.path("user").asText();
    readerPassword = Files.readString(Path.of(connection.path("passwordFile").asText())).trim();
    jdbcUrl = "jdbc:mysql://" + connection.path("host").asText() + ":" + connection.path("port").asInt()
        + "/" + connection.path("schema").asText()
        + "?useSSL=false&allowPublicKeyRetrieval=true&connectTimeout=10000&socketTimeout=60000";
    try (Connection ignored = awaitMySql(120_000)) { /* bounded environment readiness gate */ }
    admin = login("h04-numeric-admin");
    reviewer = login("h04-numeric-reviewer");
    Game project = new Game();
    project.setTenantId(1L);
    project.setGameKey("h04-numeric-" + UUID.randomUUID());
    project.setName("H04 numeric read");
    game = games.save(project).getId();
    connectionId = call(post("/api/data-platform/connections"),
        new ConnectionForm("MYSQL", "H04 numeric read fixture",
            new ConnectionSettings(ConnectorType.MYSQL, connection.path("host").asText(),
                connection.path("port").asInt(), connection.path("schema").asText(), readerUser,
                null, false, true, null, 10),
            readerPassword, true, 0),
        admin, 200).path("id").asLong();
    sliceDataset = createDataset("h04-numeric-slice", "H04 numeric slice",
        fields(discoveredFields("h04_numeric_read"), SLICE_FIELDS));
    playersDataset = createDataset("h04-numeric-players", "H04 numeric players",
        fields(discoveredFields("players"), PLAYERS_FIELDS));
    createBinding(sliceDataset, "h04_numeric_read", SLICE_FIELDS);
    createBinding(playersDataset, "players", PLAYERS_FIELDS);
  }

  @Test
  @Order(1)
  void driverObservesMysqlNumericMetadataOnTheRealConnection() throws Exception {
    try (Connection direct = awaitMySql(120_000);
        PreparedStatement statement = direct.prepareStatement(
            "SELECT id, dec7, dec6, big_signed, big_unsigned, flt, dbl, note FROM h04_numeric_read WHERE id = 1")) {
      ResultSetMetaData metadata = statement.getMetaData();
      assertThat(metadata.getColumnType(2)).isEqualTo(Types.DECIMAL);
      assertThat(metadata.getPrecision(2)).isEqualTo(12);
      assertThat(metadata.getScale(2)).isEqualTo(7);
      assertThat(metadata.getColumnTypeName(2)).isEqualTo("DECIMAL");
      assertThat(metadata.getColumnType(5)).isEqualTo(Types.BIGINT);
      assertThat(metadata.isSigned(5)).isFalse();
      assertThat(metadata.getColumnTypeName(5)).isEqualTo("BIGINT UNSIGNED");
      assertThat(metadata.getColumnType(4)).isEqualTo(Types.BIGINT);
      assertThat(metadata.isSigned(4)).isTrue();
      assertThat(metadata.getColumnTypeName(4)).isEqualTo("BIGINT");
      assertThat(metadata.getColumnType(6)).isEqualTo(Types.REAL); // Connector/J maps FLOAT to REAL
      assertThat(metadata.getColumnType(7)).isEqualTo(Types.DOUBLE);
      try (ResultSet rows = statement.executeQuery()) {
        assertThat(rows.next()).isTrue();
        Object decimal = rows.getObject("dec7");
        assertThat(decimal).isInstanceOf(BigDecimal.class);
        assertThat(((BigDecimal) decimal).compareTo(new BigDecimal("0.0000001"))).isZero();
        assertThat(((BigDecimal) decimal).scale()).isEqualTo(7);
        assertThat(rows.getObject("big_unsigned")).isEqualTo(new BigInteger("18446744073709551615"));
        assertThat(rows.getObject("big_signed")).isEqualTo(9007199254740991L);
      }
    }
  }

  @Test
  @Order(2)
  void discoveryAndPreviewReadKeepScaleTypesAndSignedBoundaries() throws Exception {
    JsonNode columns = discoveredFields("h04_numeric_read");
    assertThat(nativeType(columns, "dec7")).isEqualTo("DECIMAL(12,7)");
    assertThat(nativeType(columns, "dec6")).isEqualTo("DECIMAL(10,6)");
    assertThat(nativeType(columns, "big_unsigned")).isEqualTo("BIGINT UNSIGNED");
    assertThat(nativeType(columns, "big_signed")).isNull();
    assertThat(nativeType(columns, "flt")).isNull();
    assertThat(nativeType(columns, "dbl")).isNull();
    assertThat(nativeType(columns, "id")).isNull();
    assertThat(nativeType(columns, "note")).isNull();
    JsonNode preview = call(post("/api/data-platform/read/" + sliceDataset + "/preview"),
        sliceRequest(200), admin, 200);
    assertThat(preview.path("truncated").asBoolean()).isFalse();
    assertThat(preview.path("rows")).hasSize(7);
    assertThat(columnsOf(preview, "dec7").path("nativeType").asText()).isEqualTo("DECIMAL(12,7)");
    assertThat(columnsOf(preview, "big_unsigned").path("nativeType").asText()).isEqualTo("BIGINT UNSIGNED");
    assertThat(columnsOf(preview, "flt").has("nativeType")).isFalse();
    JsonNode first = row(preview, 0);
    assertThat(first.path("id").isNumber()).isTrue();
    assertThat(first.path("dec7").isTextual()).isTrue();
    assertThat(first.path("dec7").asText()).isEqualTo("0.0000001");
    assertThat(first.path("dec6").asText()).isEqualTo("0.100000");
    assertThat(first.path("big_signed").isNumber()).isTrue();
    assertThat(first.path("big_signed").asLong()).isEqualTo(9007199254740991L);
    assertThat(first.path("big_unsigned").isTextual()).isTrue();
    assertThat(first.path("big_unsigned").asText()).isEqualTo("18446744073709551615");
    assertThat(first.path("flt").isNumber()).isTrue();
    assertThat(first.path("dbl").isNumber()).isTrue();
    assertThat(first.path("note").asText()).isEqualTo("plain-scale");
    JsonNode second = row(preview, 1);
    assertThat(second.path("dec7").asText()).isEqualTo("0.0000000");
    assertThat(second.path("note").asText()).isEmpty();
    JsonNode third = row(preview, 2);
    assertThat(third.path("dec7").asText()).isEqualTo("-0.3000000");
    assertThat(third.path("note").isNull()).isTrue();
    assertThat(row(preview, 3).path("dec7").asText()).isEqualTo("42.5000000");
    assertThat(row(preview, 4).path("dec7").isNull()).isTrue();
    assertThat(row(preview, 5).path("big_signed").asText()).isEqualTo("-9223372036854775808");
    assertThat(row(preview, 6).path("big_signed").isTextual()).isTrue();
    assertThat(row(preview, 6).path("big_signed").asText()).isEqualTo("9223372036854775807");
    assertThat(row(preview, 1).path("big_signed").asLong()).isEqualTo(-9007199254740991L);
    assertThat(row(preview, 2).path("big_signed").isTextual()).isTrue();
    assertThat(row(preview, 2).path("big_signed").asText()).isEqualTo("9007199254740992");
    assertThat(row(preview, 3).path("big_signed").asText()).isEqualTo("-9007199254740992");
  }

  @Test
  @Order(3)
  void integerFilterBoundsAndDecimalBindingKeepTheirCurrentContract() throws Exception {
    JsonNode accepted = call(post("/api/data-platform/read/" + sliceDataset + "/preview"),
        new PreviewRequest(new Context(null, null, null, null), List.of("id", "big_signed"),
            List.of(new Filter("big_signed", Operator.EQ, "9223372036854775807")), List.of(), 20),
        admin, 200);
    assertThat(accepted.path("rows")).hasSize(1);
    call(post("/api/data-platform/read/" + sliceDataset + "/preview"),
        new PreviewRequest(new Context(null, null, null, null), List.of("id", "big_signed"),
            List.of(new Filter("big_signed", Operator.EQ, "9223372036854775808")), List.of(), 20),
        admin, 400);
    call(post("/api/data-platform/read/" + sliceDataset + "/preview"),
        new PreviewRequest(new Context(null, null, null, null), List.of("id", "big_signed"),
            List.of(new Filter("big_signed", Operator.EQ, "18446744073709551615")), List.of(), 20),
        admin, 400);
    JsonNode exact = call(post("/api/data-platform/read/" + sliceDataset + "/preview"),
        new PreviewRequest(new Context(null, null, null, null), List.of("id", "dec7"),
            List.of(new Filter("dec7", Operator.EQ, "0.0000001")), List.of(), 20),
        admin, 200);
    assertThat(exact.path("rows")).hasSize(1);
    assertThat(row(exact, 0).path("dec7").asText()).isEqualTo("0.0000001");
  }

  @Test
  @Order(4)
  void aggregationAnchorsKeepScaleAndDecimalSourcesCarryNativeType() throws Exception {
    JsonNode playersAggregation = call(post("/api/data-platform/read/" + playersDataset + "/preview"),
        new PreviewRequest(new Context(null, null, null, null), List.of("game_key", "amount_dec"),
            List.of(new Filter("game_key", Operator.IN, List.of("alpha", "beta", "p2"))), List.of(), 200,
            new Aggregation(List.of("game_key"), List.of(
                new Aggregation.Metric(Aggregation.Operation.SUM, "amount_dec"),
                new Aggregation.Metric(Aggregation.Operation.AVG, "amount_dec"),
                new Aggregation.Metric(Aggregation.Operation.MIN, "amount_dec"),
                new Aggregation.Metric(Aggregation.Operation.MAX, "amount_dec")))),
        admin, 200);
    assertThat(columnsOf(playersAggregation, "game_key").has("nativeType")).isFalse();
    assertThat(columnsOf(playersAggregation, "__gm_metric_0").path("type").asText()).isEqualTo("DECIMAL");
    assertThat(columnsOf(playersAggregation, "__gm_metric_0").path("nativeType").asText()).isEqualTo("DECIMAL(38,6)");
    Map<String, JsonNode> byGame = new HashMap<>();
    for (JsonNode item : playersAggregation.path("rows")) byGame.put(item.path("game_key").asText(), item);
    assertThat(byGame.get("alpha").path("__gm_metric_0").asText()).isEqualTo("0.300000");
    assertThat(byGame.get("beta").path("__gm_metric_0").asText()).isEqualTo("-0.300000");
    assertThat(byGame.get("p2").path("__gm_metric_0").asText()).isEqualTo("42.500000");
    // AVG/MIN/MAX: observed driver scales recorded as evidence; compared by exact value only.
    assertThat(byGame.get("alpha").path("__gm_metric_2").asText()).isEqualTo("0.100000");
    assertThat(byGame.get("alpha").path("__gm_metric_3").asText()).isEqualTo("0.200000");
    assertThat(new BigDecimal(byGame.get("alpha").path("__gm_metric_1").asText())
        .compareTo(new BigDecimal("0.15"))).isZero();
    assertThat(new BigDecimal(byGame.get("p2").path("__gm_metric_1").asText())
        .compareTo(new BigDecimal("0.1"))).isZero();
    assertThat(byGame.get("alpha").path("__gm_metric_1").asText()).doesNotContain("E");
    JsonNode sliceAggregation = call(post("/api/data-platform/read/" + sliceDataset + "/preview"),
        new PreviewRequest(new Context(null, null, null, null), List.of("note", "dec7"),
            List.of(), List.of(), 200,
            new Aggregation(List.of("note"), List.of(new Aggregation.Metric(Aggregation.Operation.SUM, "dec7")))),
        admin, 200);
    Map<String, JsonNode> byNote = new HashMap<>();
    for (JsonNode item : sliceAggregation.path("rows")) {
      String key = item.path("note").isNull() ? "<null>" : item.path("note").asText();
      byNote.put(key, item);
    }
    assertThat(byNote.get("plain-scale").path("__gm_metric_0").asText()).isEqualTo("0.0000001");
    assertThat(byNote.get("").path("__gm_metric_0").asText()).isEqualTo("0.0000000");
    assertThat(byNote.get("boundary").path("__gm_metric_0").asText()).isEqualTo("42.5000000");
    assertThat(byNote.get("<null>").path("__gm_metric_0").asText()).isEqualTo("-0.3000000");
    JsonNode sliceAverage = call(post("/api/data-platform/read/" + sliceDataset + "/preview"),
        new PreviewRequest(new Context(null, null, null, null), List.of("dec7"),
            List.of(), List.of(), 200,
            new Aggregation(List.of(), List.of(new Aggregation.Metric(Aggregation.Operation.AVG, "dec7")))),
        admin, 200);
    String observedAverage = row(sliceAverage, 0).path("__gm_metric_0").asText();
    assertThat(new BigDecimal(observedAverage).compareTo(new BigDecimal("10.550000025"))).isZero();
    assertThat(observedAverage).doesNotContain("E");
  }

  @Test
  @Order(5)
  void continuousCursorBatchesAccumulateTheOrderedP2PrefixAndMatchPreviewTypeSensitively() throws Exception {
    JsonNode preview = call(post("/api/data-platform/read/" + playersDataset + "/preview"),
        playersRequest(200), admin, 200);
    assertThat(preview.path("rows")).hasSize(200);
    JsonNode opened = call(post("/api/data-platform/read/" + playersDataset + "/sessions"),
        playersRequest(200), admin, 200);
    String token = opened.path("cursor").asText();
    List<JsonNode> accumulated = new ArrayList<>();
    int[] expectedSizes = {200, 200, 25};
    for (int sequence = 0; sequence < 3; sequence++) {
      JsonNode page = sequence == 0 ? opened
          : call(post("/api/data-platform/sessions/" + token + "/next"),
              new QuerySessionController.Next(sequence), admin, 200);
      assertThat(page.path("batch").path("rows")).hasSize(expectedSizes[sequence]);
      assertThat(page.path("batch").path("hasMore").asBoolean()).isEqualTo(sequence < 2);
      page.path("batch").path("rows").forEach(accumulated::add);
    }
    assertThat(accumulated).hasSize(425);
    p2StreamRows = json.valueToTree(accumulated);
    call(delete("/api/data-platform/sessions/" + token), null, admin, 200);
    for (int index = 0; index < 200; index++) {
      JsonNode previewRow = preview.path("rows").get(index);
      JsonNode streamRow = accumulated.get(index);
      assertThat(streamRow.path("id").asLong()).isEqualTo(1001L + index);
      assertThat(streamRow.path("amount_dec").asText()).isEqualTo("0.100000");
      assertThat(streamRow.path("uint_big").asText()).isEqualTo("18446744073709551615");
      for (Iterator<String> names = previewRow.fieldNames(); names.hasNext(); ) {
        String field = names.next();
        assertThat(typeSensitiveEqual(previewRow.get(field), streamRow.get(field)))
            .as("preview/stream mismatch at row %d field %s", index, field)
            .isTrue();
      }
    }
  }

  @Test
  void savedQueryCursorUsesBoundParametersAcrossPagesAndRejectsAnUpdatedVersion() throws Exception {
    var definition = new PreviewRequest(new Context(null, null, null, null), List.of("id"),
        List.of(new Filter("id", Operator.GTE, 3), new Filter("dec7", Operator.NOT_NULL, null)),
        List.of(new Sort("id", false)), 2);
    var presentation = new QuestionContract.Presentation(List.of("id"), Map.of());
    var form = new QuestionContract.Form("Saved cursor parameters", "", sliceDataset, definition,
        QuestionContract.Visibility.PRIVATE, null, 0L, presentation, null);
    long question = call(post("/api/data-platform/questions"), form, admin, 200).path("id").asLong();
    String path = "/api/data-platform/questions/" + question;
    var parameters = new QuestionContract.Run(0L, Map.of("id", "1"));
    var preview = call(post(path + "/run"), parameters, admin, 200);
    var opened = call(post(path + "/sessions"), parameters, admin, 200);
    String session = "/api/data-platform/sessions/" + opened.path("cursor").asText();
    try {
      assertThat(opened.path("batch").path("rows")).isEqualTo(preview.path("rows"));
      assertThat(opened.path("batch").path("rows")).extracting(row -> row.path("id").asInt())
          .containsExactly(1, 2);
      assertThat(opened.path("batch").path("hasMore").asBoolean()).isTrue();
      var next = new QuerySessionController.Next(1);
      var second = call(post(session + "/next"), next, admin, 200);
      assertThat(second.path("batch").path("rows")).extracting(row -> row.path("id").asInt())
          .containsExactly(3, 4);
      assertThat(second.path("batch").path("hasMore").asBoolean()).isFalse();
      assertThat(call(post(session + "/next"), next, admin, 200)).isEqualTo(second);

      var defaults = call(post(path + "/sessions"), new QuestionContract.Run(0L, Map.of()), admin, 200);
      try {
        assertThat(defaults.path("batch").path("rows")).extracting(row -> row.path("id").asInt())
            .containsExactly(3, 4);
      } finally {
        call(delete("/api/data-platform/sessions/" + defaults.path("cursor").asText()), null, admin, 200);
      }
      call(post(path + "/sessions"), new QuestionContract.Run(null, Map.of("id", 1)), admin, 400);
      call(post(path + "/sessions"), new QuestionContract.Run(0L, Map.of("dec7", 1)), admin, 400);
      call(post(path + "/sessions"), new QuestionContract.Run(0L, Map.of("id", "not an integer")), admin, 400);

      var updated = new QuestionContract.Form("Saved cursor parameters updated", "", sliceDataset,
          definition, QuestionContract.Visibility.PRIVATE, null, 0L, presentation, null);
      call(put(path), updated, admin, 200);
      assertThat(call(post(session + "/next"), next, admin, 409).has("batch")).isFalse();
      call(post(path + "/sessions"), parameters, admin, 409);
    } finally {
      call(delete(session), null, admin, 200);
    }
  }

  @Test
  @Order(6)
  void fullExportCsvMatchesStreamValuesByExactNumberTextAndReEncoding() throws Exception {
    JsonNode sliceStream = call(post("/api/data-platform/read/" + sliceDataset + "/sessions"),
        sliceRequest(200), admin, 200);
    sliceStreamRows = sliceStream.path("batch").path("rows");
    assertThat(sliceStreamRows).hasSize(7);
    call(delete("/api/data-platform/sessions/" + sliceStream.path("cursor").asText()), null, admin, 200);
    long playersQuestion = call(post("/api/data-platform/questions"),
        new QuestionContract.Form("H04 p2 export", "", playersDataset, playersRequest(200),
            QuestionContract.Visibility.PRIVATE, null, 0), admin, 200).path("id").asLong();
    long sliceQuestion = call(post("/api/data-platform/questions"),
        new QuestionContract.Form("H04 slice export", "", sliceDataset, sliceRequest(200),
            QuestionContract.Visibility.PRIVATE, null, 0), admin, 200).path("id").asLong();
    CsvEvidence players = exportAndRead(playersQuestion);
    CsvEvidence slice = exportAndRead(sliceQuestion);
    assertThat(players.job.getRowCount()).isEqualTo(425);
    assertThat(slice.job.getRowCount()).isEqualTo(7);
    E2Result playersResult = compareStreamToCsv(p2StreamRows, players);
    assertThat(playersResult.mismatches()).isEmpty();
    assertThat(playersResult.lossyEmptyCells()).isZero();
    E2Result sliceResult = compareStreamToCsv(sliceStreamRows, slice);
    assertThat(sliceResult.mismatches()).isEmpty();
    assertThat(sliceResult.lossyEmptyCells()).isEqualTo(21);
    assertThat(reencodeMismatches(players.writerRows, players)).isEmpty();
    assertThat(reencodeMismatches(slice.writerRows, slice)).isEmpty();
    assertSliceWriterCellsAvoidDoubleTransit(slice.writerRows);
    // Controlled counterexample: if the captured Writer input differs from what the file really
    // contains, the E3 assertion must fail — proving it binds the actual Writer.row cells, not
    // the API JSON (which is only used by the independent E2 comparison above).
    List<List<?>> mutated = new ArrayList<>();
    for (List<?> row : slice.writerRows) mutated.add(new ArrayList<Object>(row));
    @SuppressWarnings("unchecked") // runtime type is ArrayList<Object> from the copy above
    List<Object> tamperedRow = (List<Object>) mutated.get(1);
    tamperedRow.set(1, "tampered-not-what-was-written");
    assertThat(reencodeMismatches(mutated, slice)).isNotEmpty();
    assertThat(slice.cells.get(3).get(1)).isEqualTo("'-0.3000000"); // negative formula guard kept
    assertThat(players.lineTexts).allSatisfy(line -> assertThat(line).endsWith("\r\n"));
  }

  @Test
  @Order(7)
  void comparatorCounterexamplesStaySharpAndRegisterNonInvertibility() throws Exception {
    assertThat(typeSensitiveEqual(json.readTree("3"), json.readTree("\"3\""))).isFalse();
    assertThat(typeSensitiveEqual(json.readTree("null"), json.readTree("\"\""))).isFalse();
    assertThat(typeSensitiveEqual(json.readTree("\"0.100000\""), json.readTree("\"0.1\""))).isFalse();
    assertThat(typeSensitiveEqual(json.readTree("3"), json.readTree("3"))).isTrue();
    // csv(-x) and csv('-x) produce the same guarded cell (registered NON_INVERTIBLE); a
    // leading-space " -x" stays distinguishable from both.
    String negative = ExportArtifacts.csv("-x");
    String quotedNegative = ExportArtifacts.csv("'-x");
    assertThat(negative).isEqualTo(quotedNegative); // NON_INVERTIBLE collision
    assertThat(ExportArtifacts.csv(" -x")).isNotEqualTo(negative);
    String parsedNegative = parseCells(negative).get(0);
    String parsedQuotedNegative = parseCells(quotedNegative).get(0);
    assertThat(parsedNegative).isEqualTo(parsedQuotedNegative);
    assertThat(decodeProtected(parsedNegative)).isEqualTo("-x"); // decode takes the unquoted side
    assertThat(decodeProtected(parseCells(ExportArtifacts.csv(" -x")).get(0))).isEqualTo(" -x");
    // E2 classification: null and empty string both land on an empty cell (PASS_LOSSY_EMPTY).
    assertThat(classifyEmptyCell(json.readTree("null"), "")).isEqualTo(E2Classification.PASS_LOSSY_EMPTY);
    assertThat(classifyEmptyCell(json.readTree("\"\""), "")).isEqualTo(E2Classification.PASS_LOSSY_EMPTY);
    assertThat(classifyEmptyCell(json.readTree("\"x\""), "")).isEqualTo(E2Classification.MISMATCH);
  }

  @AfterAll
  void removeExportArtifacts() throws Exception {
    Path exports = exportDirectory();
    if (Files.exists(exports)) {
      try (var files = Files.walk(exports)) {
        files.sorted(Comparator.reverseOrder()).forEach(path -> {
          try { Files.delete(path); } catch (Exception ignored) { }
        });
      }
    }
  }

  record CsvEvidence(DatasetJob job, List<List<String>> cells, List<String> lineTexts, String headerLine,
      List<List<?>> writerRows) {}
  record E2Result(List<String> mismatches, int lossyEmptyCells) {}
  enum E2Classification { MATCH, PASS_LOSSY_EMPTY, MISMATCH }

  Connection awaitMySql(long timeoutMillis) throws Exception {
    long deadline = System.currentTimeMillis() + timeoutMillis;
    SQLException last = null;
    while (System.currentTimeMillis() < deadline) {
      try {
        return DriverManager.getConnection(jdbcUrl, readerUser, readerPassword);
      } catch (SQLException failure) {
        last = failure;
        Thread.sleep(2000);
      }
    }
    throw new IllegalStateException("MySQL 环境在限定时间内未就绪", last);
  }

  String login(String prefix) throws Exception {
    String username = prefix + "-" + UUID.randomUUID();
    User user = new User();
    user.setUsername(username);
    user.setPassword(encoder.encode("h04-numeric-read-password"));
    user.setRole("ADMIN");
    user.setTenantId(1L);
    users.save(user);
    return call(post("/api/auth/login"),
        Map.of("username", username, "password", "h04-numeric-read-password"), null, 200)
        .path("token").asText();
  }

  JsonNode call(MockHttpServletRequestBuilder request, Object body, String token, int expected) throws Exception {
    if (token != null) request.header("Authorization", "Bearer " + token);
    if (body != null) request.contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsBytes(body));
    var response = mvc.perform(request).andReturn().getResponse();
    assertThat(response.getStatus())
        .as("HTTP status; safe response: %s",
            response.getContentAsString().replaceAll("\"token\":\"[^\"]+\"", "\"token\":\"[REDACTED]\""))
        .isEqualTo(expected);
    String content = response.getContentAsString();
    return content.isBlank() ? json.createObjectNode() : json.readTree(content).path("data");
  }

  JsonNode discoveredFields(String object) throws Exception {
    return call(get("/api/data-platform/connections/" + connectionId + "/fields")
        .param("namespace", connection.path("schema").asText()).param("object", object), null, admin, 200);
  }

  static String nativeType(JsonNode columns, String name) {
    for (JsonNode column : columns)
      if (column.path("name").asText().equals(name))
        return column.path("nativeType").isMissingNode() ? null : column.path("nativeType").asText(null);
    throw new AssertionError("column not discovered: " + name);
  }

  long createDataset(String key, String name, List<Field> form) throws Exception {
    return call(post("/api/data-platform/datasets"),
        new DatasetForm(game, key, name, form, 0), admin, 200).path("id").asLong();
  }

  static List<Field> fields(JsonNode discovered, List<String> names) {
    List<Field> form = new ArrayList<>();
    for (String name : names) {
      JsonNode column = null;
      for (JsonNode candidate : discovered)
        if (candidate.path("name").asText().equals(name)) { column = candidate; break; }
      if (column == null) throw new AssertionError("column not discovered: " + name);
      form.add(new Field(name, ValueType.valueOf(column.path("type").asText()),
          column.path("nativeType").isMissingNode() ? null : column.path("nativeType").asText(null),
          column.path("nullable").asBoolean()));
    }
    return form;
  }

  void createBinding(long dataset, String object, List<String> datasetFields) throws Exception {
    String schema = connection.path("schema").asText();
    List<FieldMapping> mapping = new ArrayList<>();
    for (String name : datasetFields) mapping.add(new FieldMapping(name, name));
    long bindingId = call(post("/api/data-platform/bindings"),
        new BindingForm(dataset, connectionId, "H04 numeric " + object, schema, object,
            mapping, List.of(), List.of(), Distribution.DEDICATED_OBJECT, true, 0, null),
        admin, 200).path("id").asLong();
    call(post("/api/data-platform/routes"),
        new RouteForm(dataset, bindingId, "Default", new ScopePolicy(Map.of()), 1, true, 0), admin, 200);
  }

  PreviewRequest sliceRequest(int limit) {
    return new PreviewRequest(new Context(null, null, null, null), SLICE_FIELDS, List.of(),
        List.of(new Sort("id", false)), limit);
  }

  PreviewRequest playersRequest(int limit) {
    return new PreviewRequest(new Context(null, null, null, null), PLAYERS_FIELDS,
        List.of(new Filter("game_key", Operator.EQ, "p2")),
        List.of(new Sort("id", false)), limit);
  }

  static JsonNode row(JsonNode result, int index) { return result.path("rows").get(index); }

  static JsonNode columnsOf(JsonNode result, String field) {
    for (JsonNode column : result.path("fields"))
      if (column.path("name").asText().equals(field)) return column;
    throw new AssertionError("column not returned: " + field);
  }

  static boolean typeSensitiveEqual(JsonNode left, JsonNode right) {
    if (left.getNodeType() != right.getNodeType()) return false;
    if (left.isTextual()) return left.asText().equals(right.asText());
    return left.equals(right);
  }

  static String decodeProtected(String cell) {
    if (!cell.startsWith("'")) return cell;
    String rest = cell.substring(1);
    String significant = rest.stripLeading();
    boolean guarded = !significant.isEmpty() && "=+-@".indexOf(significant.charAt(0)) >= 0
        || rest.startsWith("\t") || rest.startsWith("\r") || rest.startsWith("\n");
    return guarded ? rest : cell;
  }

  CsvEvidence exportAndRead(long question) throws Exception {
    // E3-01: capture the exact cells DatasetJobRunner hands to ExportArtifacts.Writer.row at the
    // production call boundary (package-private test-only observer; restored in finally). The
    // first captured row is the header columns list, the rest are the pre-encoding data rows.
    List<List<?>> writerRows = new ArrayList<>();
    artifacts.rowObserver(writerRows::add);
    DatasetJob finished;
    try {
      long job = call(post("/api/data-platform/questions/" + question + "/exports"),
          Map.of("version", 0, "requestKey", UUID.randomUUID().toString()), admin, 200).path("id").asLong();
      DatasetJob queued = jobs.findById(job).orElseThrow();
      assertThat(queued.getApprovalState()).isEqualTo(ApprovalState.PENDING);
      call(post("/api/data-platform/jobs/" + job + "/approve"),
          Map.of("approvalFingerprint", queued.getApprovalFingerprint()), reviewer, 200);
      runner.run(job);
      finished = jobs.findById(job).orElseThrow();
    } finally {
      artifacts.rowObserver(null); // shared singleton bean: always restore production behaviour
    }
    assertThat(finished.getStatus()).isEqualTo("SUCCEEDED");
    assertThat(finished.getFailure()).isNull();
    String text = Files.readString(exportDirectory().resolve(finished.getArtifactKey()), StandardCharsets.UTF_8);
    assertThat(text.charAt(0)).isEqualTo('\uFEFF'); // production BOM kept
    text = text.substring(1);
    List<List<String>> cells = new ArrayList<>();
    List<String> lines = new ArrayList<>();
    int[] bounds = new int[2];
    int start = 0;
    while (start < text.length()) {
      int end = parseRow(text, start, bounds);
      cells.add(parseCells(text.substring(start, end - bounds[1])));
      lines.add(text.substring(start, end));
      start = end;
    }
    return new CsvEvidence(finished, cells, lines, lines.get(0), List.copyOf(writerRows));
  }

  /** RFC-4180 row scan; returns the index after the row terminator and stores terminator width. */
  static int parseRow(String text, int start, int[] widths) {
    boolean quoted = false;
    int index = start;
    while (index < text.length()) {
      char current = text.charAt(index);
      if (quoted) {
        if (current == '"' && index + 1 < text.length() && text.charAt(index + 1) == '"') index += 2;
        else if (current == '"') { quoted = false; index++; }
        else index++;
      } else if (current == '"') { quoted = true; index++; }
      else if (current == '\r' && index + 1 < text.length() && text.charAt(index + 1) == '\n') {
        widths[1] = 2; return index + 2;
      } else if (current == '\n') { widths[1] = 1; return index + 1; }
      else index++;
    }
    widths[1] = 0; return index;
  }

  static List<String> parseCells(String rowText) {
    List<String> cells = new ArrayList<>();
    StringBuilder cell = new StringBuilder();
    boolean quoted = false;
    int index = 0;
    while (index < rowText.length()) {
      char current = rowText.charAt(index);
      if (quoted) {
        if (current == '"' && index + 1 < rowText.length() && rowText.charAt(index + 1) == '"') {
          cell.append('"'); index += 2;
        } else if (current == '"') { quoted = false; index++; }
        else { cell.append(current); index++; }
      } else if (current == '"' && cell.length() == 0) { quoted = true; index++; }
      else if (current == ',') { cells.add(cell.toString()); cell.setLength(0); index++; }
      else { cell.append(current); index++; }
    }
    cells.add(cell.toString());
    return cells;
  }

  E2Classification classifyCell(JsonNode value, String cell) {
    if (value == null) return E2Classification.MISMATCH;
    String decoded = decodeProtected(cell);
    if (value.isNull() || (value.isTextual() && value.asText().isEmpty()))
      return decoded.isEmpty() ? E2Classification.PASS_LOSSY_EMPTY : E2Classification.MISMATCH;
    if (decoded.isEmpty()) return E2Classification.MISMATCH;
    if (value.isNumber())
      return value.decimalValue().compareTo(new BigDecimal(decoded)) == 0
          ? E2Classification.MATCH : E2Classification.MISMATCH;
    if (value.isTextual()) return value.asText().equals(decoded) ? E2Classification.MATCH : E2Classification.MISMATCH;
    if (value.isBoolean()) return decoded.equals(value.asBoolean() ? "true" : "false")
        ? E2Classification.MATCH : E2Classification.MISMATCH;
    return E2Classification.MISMATCH; // Map/List structures are out of scope for this slice (SKIP)
  }

  static E2Classification classifyEmptyCell(JsonNode value, String cell) {
    if (value.isNull() || (value.isTextual() && value.asText().isEmpty()))
      return cell.isEmpty() ? E2Classification.PASS_LOSSY_EMPTY : E2Classification.MISMATCH;
    return E2Classification.MISMATCH;
  }

  E2Result compareStreamToCsv(JsonNode streamRows, CsvEvidence csv) {
    List<String> mismatches = new ArrayList<>();
    int lossy = 0;
    List<String> header = parseCells(csv.headerLine.replaceFirst("\r?\n$", ""));
    assertThat(header).hasSize(csv.cells.get(0).size());
    assertThat(csv.cells).hasSize(streamRows.size() + 1);
    for (int row = 0; row < streamRows.size(); row++) {
      JsonNode streamRow = streamRows.get(row);
      List<String> csvRow = csv.cells.get(row + 1);
      for (int column = 0; column < header.size(); column++) {
        String field = header.get(column);
        JsonNode value = streamRow.get(field);
        E2Classification verdict = classifyCell(value, csvRow.get(column));
        if (verdict == E2Classification.PASS_LOSSY_EMPTY) lossy++;
        else if (verdict == E2Classification.MISMATCH)
          mismatches.add("row " + row + " field " + field + " api=" + value + " csv=" + csvRow.get(column));
      }
    }
    return new E2Result(mismatches, lossy);
  }

  /**
   * E3: re-encode every row actually handed to ExportArtifacts.Writer.row (captured by the
   * test-only observer at the production call boundary) through the same csv() encoder and
   * compare with the real file's raw line bytes including the CRLF terminator. Never
   * reconstructs inputs from API JSON; returns at most a few mismatches plus a total count.
   */
  List<String> reencodeMismatches(List<List<?>> writerRows, CsvEvidence csv) {
    List<String> mismatches = new ArrayList<>();
    if (writerRows.size() != csv.lineTexts.size())
      mismatches.add("line count writer=" + writerRows.size() + " file=" + csv.lineTexts.size());
    int rows = Math.min(writerRows.size(), csv.lineTexts.size());
    int total = 0;
    for (int row = 0; row < rows; row++) {
      StringJoiner expected = new StringJoiner(",", "", "\r\n");
      for (Object value : writerRows.get(row)) expected.add(ExportArtifacts.csv(value));
      if (!expected.toString().equals(csv.lineTexts.get(row))) {
        total++;
        if (mismatches.size() < 5)
          mismatches.add("row " + row + " reencoded=" + expected + " file=" + csv.lineTexts.get(row));
      }
    }
    if (total > mismatches.size()) mismatches.add("... " + total + " mismatching lines in total");
    return mismatches;
  }

  /**
   * E3 type evidence: the numeric-sensitive slice columns must reach Writer.row exactly as the
   * connector-side normalization produced them. DECIMAL columns (dec7/dec6) arrive as plain
   * scale text (toPlainString) or null; BIGINT/BIGINT UNSIGNED columns (big_signed/big_unsigned)
   * arrive as exact Long while within 2^53 or as normalized String beyond it (and for the whole
   * unsigned range), never null-unsafe. Double/Float on any of these columns would mean a lossy
   * floating-point transit; none of them may appear. FLOAT/DOUBLE columns may legitimately stay
   * Float/Double (binary floats) and are therefore not listed.
   */
  void assertSliceWriterCellsAvoidDoubleTransit(List<List<?>> writerRows) {
    List<?> header = writerRows.get(0);
    for (String column : List.of("dec7", "dec6")) {
      int index = header.indexOf(column);
      assertThat(index).as("slice header lacks %s", column).isGreaterThanOrEqualTo(0);
      for (int row = 1; row < writerRows.size(); row++) {
        Object value = writerRows.get(row).get(index);
        assertThat(value == null || value instanceof String)
            .as("row %d column %s must be scale text (String) or null, was %s", row, column,
                value == null ? "null" : value.getClass().getName())
            .isTrue();
      }
    }
    for (String column : List.of("big_signed", "big_unsigned")) {
      int index = header.indexOf(column);
      assertThat(index).as("slice header lacks %s", column).isGreaterThanOrEqualTo(0);
      for (int row = 1; row < writerRows.size(); row++) {
        Object value = writerRows.get(row).get(index);
        assertThat(value == null || value instanceof Long || value instanceof String)
            .as("row %d column %s must be exact Long, normalized String or null, was %s",
                row, column, value == null ? "null" : value.getClass().getName())
            .isTrue();
      }
    }
  }
}
