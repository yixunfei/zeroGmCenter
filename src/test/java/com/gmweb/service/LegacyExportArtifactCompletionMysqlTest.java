package com.gmweb.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.reset;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.gmweb.model.ExportJob;
import com.gmweb.model.LegacyExportArtifactFact;
import com.gmweb.model.QueryDefinition;
import com.gmweb.platform.ObjectStore;
import com.gmweb.repo.DataSourceRepository;
import com.gmweb.repo.LegacyExportArtifactFactRepository;
import com.gmweb.repo.LegacyExportArtifactSql;
import com.gmweb.security.AuthorizationService;
import com.gmweb.security.TenantContext;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.sql.Timestamp;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.boot.test.mock.mockito.SpyBean;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * Real MySQL gate for the completion transaction: the LONGTEXT facts payload, the guarded job
 * update, the FK link and the cascade must behave the same as in the accepted H2 fixtures.
 */
@SpringBootTest(
    properties = {
      "spring.jpa.hibernate.ddl-auto=validate",
      "app.data-platform.worker.enabled=false",
      "app.worker.scheduling.enabled=false",
      "spring.datasource.hikari.maximum-pool-size=12",
      "spring.datasource.hikari.connection-timeout=10000",
      "app.platform.export.download-ttl-seconds=900"
    })
@EnabledIfEnvironmentVariable(named = "GM_PLATFORM_MYSQL", matches = ".+")
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class LegacyExportArtifactCompletionMysqlTest {
  private static String adminUrl;
  private static String adminUser;
  private static String adminPassword;
  private static String schema;

  @Autowired LegacyExportArtifactCompletionService completion;
  @Autowired LegacyExportArtifactFactory factory;
  @Autowired LegacyExportArtifactFactRepository factRepository;
  @Autowired JdbcTemplate jdbc;
  @SpyBean LegacyExportArtifactSql sql;
  @MockBean AuthorizationService authorization;
  @MockBean ObjectStore objectStore;
  @MockBean DailyExportQuota quotas;
  @MockBean MetricsService metrics;
  @MockBean DataSourceRepository dataSources;
  @MockBean DataSourceExecutionService execution;
  @MockBean CommandWorker commandWorker;
  @MockBean UnifiedTaskWorker unifiedTaskWorker;
  @MockBean MailScheduler mailScheduler;
  @MockBean OutboxWorker outboxWorker;

  @DynamicPropertySource
  static void database(DynamicPropertyRegistry properties) throws Exception {
    JsonNode descriptor =
        new ObjectMapper().readTree(Files.readString(Path.of(System.getenv("GM_PLATFORM_MYSQL"))));
    adminUrl = descriptor.path("url").asText();
    adminUser = descriptor.path("username").asText();
    adminPassword = Files.readString(Path.of(descriptor.path("passwordFile").asText())).trim();
    schema = "H20_AC_" + Long.toUnsignedString(System.nanoTime(), 36);
    try (Connection connection = DriverManager.getConnection(adminUrl, adminUser, adminPassword);
        Statement statement = connection.createStatement()) {
      statement.executeUpdate("CREATE SCHEMA `" + schema + "` CHARACTER SET utf8mb4");
    }
    properties.add("spring.datasource.url", LegacyExportArtifactCompletionMysqlTest::testUrl);
    properties.add("spring.datasource.username", () -> adminUser);
    properties.add("spring.datasource.password", () -> adminPassword);
  }

  @BeforeEach
  void clean() {
    reset(sql);
    TenantContext.set(tenant());
    jdbc.update("DELETE FROM legacy_export_artifact_facts");
    jdbc.update("DELETE FROM export_jobs");
  }

  @AfterEach
  void clear() {
    reset(sql);
    TenantContext.clear();
  }

  @AfterAll
  static void dropSchema() throws Exception {
    if (adminUrl == null) return;
    try (Connection connection = DriverManager.getConnection(adminUrl, adminUser, adminPassword);
        Statement statement = connection.createStatement()) {
      statement.executeUpdate("DROP SCHEMA IF EXISTS `" + schema + "`");
      try (PreparedStatement query =
          connection.prepareStatement(
              "SELECT COUNT(*) FROM information_schema.schemata WHERE schema_name=?")) {
        query.setString(1, schema);
        try (ResultSet result = query.executeQuery()) {
          assertThat(result.next()).isTrue();
          assertThat(result.getInt(1)).as("only this test schema is dropped").isZero();
        }
      }
    }
  }

  @Test
  void theMysqlSchemaCarriesTheFactsTableAndTheJobLink() {
    assertThat(
            jdbc.queryForObject(
                "SELECT COUNT(*) FROM flyway_schema_history WHERE version='56' AND success=1",
                Integer.class))
        .isEqualTo(1);
    assertThat(jdbc.queryForObject("SELECT @@session.time_zone", String.class)).isEqualTo("+00:00");
    assertThat(
            jdbc.queryForObject(
                "SELECT DATA_TYPE FROM information_schema.columns"
                    + " WHERE table_schema=? AND table_name='legacy_export_artifact_facts'"
                    + " AND column_name='payload_json'",
                String.class,
                schema))
        .isEqualTo("longtext");
    assertThat(
            jdbc.queryForObject(
                "SELECT COUNT(*) FROM information_schema.table_constraints"
                    + " WHERE table_schema=? AND table_name='legacy_export_artifact_facts'"
                    + " AND constraint_name='uq_legacy_artifact_facts_job'",
                Integer.class,
                schema))
        .isEqualTo(1);
  }

  @Test
  void oneTransactionPersistsDecodableFactsAndCompletesTheJob() {
    long tenant = tenant();
    long jobId = runningJob(tenant);
    LegacyExportArtifactDraft draft = draft(tenant, jobId, "exports/" + tenant + "/" + jobId + ".csv");

    ExportJob completed = completion.complete(tenant, jobId, draft, "token-mysql");

    assertThat(completed.getStatus()).isEqualTo(ExportJob.SUCCEEDED);
    assertThat(completed.getArtifactFactsId()).isNotNull();
    LegacyExportArtifactFact row =
        factRepository.findByTenantIdAndExportJobId(tenant, jobId).orElseThrow();
    assertThat(row.getId()).isEqualTo(completed.getArtifactFactsId());
    assertThat(row.getGeneratedAt().getNano() % 1_000).isZero();
    assertThat(row.getPayloadSha256())
        .isEqualTo(
            ExportProjectionPlan.sha256(row.getPayloadJson().getBytes(StandardCharsets.UTF_8)));
    LegacyExportArtifactFacts decoded =
        LegacyExportArtifactFactsCodec.decode(
            new LegacyExportArtifactPayload(
                row.getPayloadJson().getBytes(StandardCharsets.UTF_8), row.getPayloadSha256()));
    assertThat(decoded).isEqualTo(draft.factsAt(row.getGeneratedAt()));
    Timestamp expires =
        jdbc.queryForObject(
            "SELECT token_expires_at FROM export_jobs WHERE id=?", Timestamp.class, jobId);
    // token_expires_at is the legacy TIMESTAMP(0) column, so the database-computed deadline is the
    // same instant truncated to the second: within one second below the configured lifetime.
    assertThat(expires.toInstant())
        .isBetween(row.getGeneratedAt().plusSeconds(899), row.getGeneratedAt().plusSeconds(906));
    assertThat(
            jdbc.queryForObject(
                "SELECT artifact_facts_id FROM export_jobs WHERE id=?", Long.class, jobId))
        .isEqualTo(row.getId());
    // UTC control: the entity read and the raw database epoch agree for every SQL-written instant.
    assertThat(completed.getTokenExpiresAt().getEpochSecond())
        .isEqualTo(epochSeconds("export_jobs", "token_expires_at", jobId));
    assertThat(completed.getUpdatedAt().getEpochSecond())
        .isEqualTo(epochSeconds("export_jobs", "updated_at", jobId));
    assertThat(row.getGeneratedAt().getEpochSecond())
        .isEqualTo(epochSeconds("legacy_export_artifact_facts", "generated_at", jobId));
  }

  @Test
  void aDuplicateCompletionIsRejectedAndTheWinnerStaysIntact() {
    long tenant = tenant();
    long jobId = runningJob(tenant);
    ExportJob winner =
        completion.complete(
            tenant, jobId, draft(tenant, jobId, "exports/winner.csv"), "winner");

    assertThatThrownBy(
            () ->
                completion.complete(
                    tenant, jobId, draft(tenant, jobId, "exports/loser.csv"), "loser"))
        .isInstanceOf(LegacyExportArtifactFactsException.class)
        .hasMessageContaining("not running");

    assertThat(jdbc.queryForObject(
            "SELECT status FROM export_jobs WHERE id=?", String.class, jobId))
        .isEqualTo(ExportJob.SUCCEEDED);
    assertThat(jdbc.queryForObject(
            "SELECT download_token FROM export_jobs WHERE id=?", String.class, jobId))
        .isEqualTo("winner");
    assertThat(jdbc.queryForObject(
            "SELECT object_key FROM export_jobs WHERE id=?", String.class, jobId))
        .isEqualTo(winner.getObjectKey());
    assertThat(factRows(jobId)).isEqualTo(1);
  }

  @Test
  void aFailedJobUpdateRollsBackTheFactsInsert() {
    long tenant = tenant();
    long jobId = runningJob(tenant);
    doReturn(0)
        .when(sql)
        .markSucceeded(
            anyLong(), anyLong(), anyString(), anyInt(), anyString(), anyString(), anyLong(),
            anyLong());

    assertThatThrownBy(
            () ->
                completion.complete(
                    tenant, jobId, draft(tenant, jobId, "exports/rollback.csv"), "token"))
        .isInstanceOf(LegacyExportArtifactFactsException.class)
        .hasMessageContaining("did not match");

    assertThat(factRows(jobId)).isZero();
    assertThat(jdbc.queryForObject(
            "SELECT status FROM export_jobs WHERE id=?", String.class, jobId))
        .isEqualTo(ExportJob.RUNNING);
  }

  @Test
  void twoConcurrentCompletionsProduceExactlyOneWinner() throws Exception {
    long tenant = tenant();
    long jobId = runningJob(tenant);
    LegacyExportArtifactDraft first = draft(tenant, jobId, "exports/first.csv");
    LegacyExportArtifactDraft second = draft(tenant, jobId, "exports/second.csv");
    CountDownLatch start = new CountDownLatch(1);
    ExecutorService pool = Executors.newFixedThreadPool(2);
    AtomicInteger wins = new AtomicInteger();
    AtomicInteger losses = new AtomicInteger();
    try {
      Future<?> one =
          pool.submit(
              () -> {
                start.await();
                try {
                  completion.complete(tenant, jobId, first, "token-one");
                  wins.incrementAndGet();
                } catch (RuntimeException expected) {
                  losses.incrementAndGet();
                }
                return null;
              });
      Future<?> two =
          pool.submit(
              () -> {
                start.await();
                try {
                  completion.complete(tenant, jobId, second, "token-two");
                  wins.incrementAndGet();
                } catch (RuntimeException expected) {
                  losses.incrementAndGet();
                }
                return null;
              });
      start.countDown();
      one.get(60, TimeUnit.SECONDS);
      two.get(60, TimeUnit.SECONDS);
    } finally {
      pool.shutdownNow();
      assertThat(pool.awaitTermination(15, TimeUnit.SECONDS)).isTrue();
    }

    assertThat(wins.get()).isEqualTo(1);
    assertThat(losses.get()).isEqualTo(1);
    assertThat(factRows(jobId)).isEqualTo(1);
    assertThat(jdbc.queryForObject(
            "SELECT status FROM export_jobs WHERE id=?", String.class, jobId))
        .isEqualTo(ExportJob.SUCCEEDED);
  }

  @Test
  void mysqlCompletionWinnerMakesLateFailureWriteZeroRows() throws Exception {
    long tenant = tenant();
    long jobId = runningJob(tenant);
    LegacyExportArtifactDraft draft = draft(tenant, jobId, "exports/mysql-race.csv");
    CountDownLatch failureEntered = new CountDownLatch(1);
    CountDownLatch releaseFailure = new CountDownLatch(1);
    CountDownLatch completionUpdated = new CountDownLatch(1);
    CountDownLatch releaseCompletion = new CountDownLatch(1);
    doAnswer(
            invocation -> {
              failureEntered.countDown();
              await(releaseFailure);
              return invocation.callRealMethod();
            })
        .when(sql)
        .markFailed(tenant, jobId, "late MySQL failure");
    doAnswer(
            invocation -> {
              int updated = (int) invocation.callRealMethod();
              assertThat(updated).isOne();
              completionUpdated.countDown();
              await(releaseCompletion);
              return updated;
            })
        .when(sql)
        .markSucceeded(anyLong(), anyLong(), anyString(), anyInt(), anyString(), anyString(),
            anyLong(), anyLong());
    ExecutorService pool = Executors.newFixedThreadPool(2);
    try {
      Future<Integer> failing = pool.submit(() -> sql.markFailed(tenant, jobId, "late MySQL failure"));
      assertThat(failureEntered.await(10, TimeUnit.SECONDS)).isTrue();
      Future<ExportJob> completing =
          pool.submit(() -> completion.complete(tenant, jobId, draft, "mysql-winner"));
      assertThat(completionUpdated.await(10, TimeUnit.SECONDS)).isTrue();
      // Commit the real completion before allowing the already-entered failure call to write.
      releaseCompletion.countDown();
      ExportJob winner = completing.get(30, TimeUnit.SECONDS);
      releaseFailure.countDown();
      assertThat(failing.get(30, TimeUnit.SECONDS)).isZero();
      LegacyExportArtifactFact facts =
          factRepository.findByTenantIdAndExportJobId(tenant, jobId).orElseThrow();
      assertThat(winner.getArtifactFactsId()).isEqualTo(facts.getId());
    } finally {
      releaseCompletion.countDown();
      releaseFailure.countDown();
      pool.shutdownNow();
      assertThat(pool.awaitTermination(10, TimeUnit.SECONDS)).isTrue();
    }
    assertThat(jdbc.queryForObject(
            "SELECT status FROM export_jobs WHERE id=?", String.class, jobId))
        .isEqualTo(ExportJob.SUCCEEDED);
    assertThat(jdbc.queryForObject(
            "SELECT object_key FROM export_jobs WHERE id=?", String.class, jobId))
        .isEqualTo(draft.identity().objectKey());
    assertThat(jdbc.queryForObject(
            "SELECT download_token FROM export_jobs WHERE id=?", String.class, jobId))
        .isEqualTo("mysql-winner");
    assertThat(jdbc.queryForObject(
            "SELECT row_count FROM export_jobs WHERE id=?", Integer.class, jobId))
        .isEqualTo(1);
    assertThat(factRows(jobId)).isOne();
  }

  @Test
  void mysqlLegalFailureWinsBeforeCompletionIsRejected() {
    long tenant = tenant();
    long jobId = runningJob(tenant);

    assertThat(sql.markFailed(tenant, jobId, "first MySQL failure")).isOne();
    assertThatThrownBy(
            () -> completion.complete(
                tenant, jobId, draft(tenant, jobId, "exports/mysql-late.csv"), "loser"))
        .isInstanceOf(LegacyExportArtifactFactsException.class)
        .hasMessageContaining("not running");

    assertThat(jdbc.queryForObject(
            "SELECT status FROM export_jobs WHERE id=?", String.class, jobId))
        .isEqualTo(ExportJob.FAILED);
    assertThat(jdbc.queryForObject(
            "SELECT artifact_facts_id FROM export_jobs WHERE id=?", Long.class, jobId))
        .isNull();
    assertThat(jdbc.queryForObject(
            "SELECT object_key FROM export_jobs WHERE id=?", String.class, jobId))
        .isNull();
    assertThat(jdbc.queryForObject(
            "SELECT download_token FROM export_jobs WHERE id=?", String.class, jobId))
        .isNull();
    assertThat(factRows(jobId)).isZero();
  }

  @Test
  void aLargeNonAsciiPayloadRoundTripsByteForByte() {
    long tenant = tenant();
    long jobId = runningJob(tenant);
    String repeated = "测试值".repeat(1_000);
    Map<String, Object> request = new LinkedHashMap<>();
    for (int index = 0; index < 12; index++) request.put("k" + index, repeated);
    LegacyExportArtifactDraft draft = draft(tenant, jobId, "exports/large.csv", request);

    completion.complete(tenant, jobId, draft, "token-large");

    LegacyExportArtifactFact row =
        factRepository.findByTenantIdAndExportJobId(tenant, jobId).orElseThrow();
    byte[] stored = row.getPayloadJson().getBytes(StandardCharsets.UTF_8);
    assertThat(stored.length)
        .as("legal payload above 64 KiB and below the 256 KiB envelope")
        .isGreaterThan(64 * 1024)
        .isLessThan(256 * 1024);
    assertThat(row.getPayloadSha256())
        .as("LONGTEXT round trip is byte-identical under utf8mb4")
        .isEqualTo(ExportProjectionPlan.sha256(stored));
    LegacyExportArtifactFacts decoded =
        LegacyExportArtifactFactsCodec.decode(
            new LegacyExportArtifactPayload(stored, row.getPayloadSha256()));
    assertThat(decoded).isEqualTo(draft.factsAt(row.getGeneratedAt()));
    assertThat(decoded.generation().request().get("k0")).isEqualTo(repeated);
  }

  @Test
  void deletingTheJobCascadesItsFacts() {
    long tenant = tenant();
    long jobId = runningJob(tenant);
    completion.complete(tenant, jobId, draft(tenant, jobId, "exports/cascade.csv"), "token");
    assertThat(factRows(jobId)).isEqualTo(1);

    jdbc.update("DELETE FROM export_jobs WHERE id=?", jobId);

    assertThat(factRows(jobId)).isZero();
  }

  private long tenant() {
    Long tenant = jdbc.queryForObject("SELECT MIN(id) FROM tenants", Long.class);
    assertThat(tenant).as("real migration fixture must provide a tenant").isNotNull();
    return tenant;
  }

  private long runningJob(long tenant) {
    jdbc.update(
        "INSERT INTO export_jobs"
            + "(tenant_id,query_key,query_json,format,status,requested_by,approval_state,"
            + "row_count,download_count,created_at,updated_at)"
            + " VALUES(?,'audit','{}','CSV',?,'owner','NOT_REQUIRED',0,0,"
            + "CURRENT_TIMESTAMP(6),CURRENT_TIMESTAMP(6))",
        tenant,
        ExportJob.RUNNING);
    return jdbc.queryForObject(
        "SELECT MAX(id) FROM export_jobs WHERE tenant_id=?", Long.class, tenant);
  }

  private LegacyExportArtifactDraft draft(long tenant, long jobId, String objectKey) {
    return draft(tenant, jobId, objectKey, Map.of("page", 0));
  }

  private LegacyExportArtifactDraft draft(
      long tenant, long jobId, String objectKey, Map<String, Object> request) {
    ExportJob job = new ExportJob();
    job.setId(jobId);
    job.setTenantId(tenant);
    job.setQueryKey("audit");
    job.setFormat("CSV");
    return factory.capture(
        job,
        definition(tenant),
        ExportProjectionPlan.of(
            ExportProjectionPlan.CURRENT_VERSION,
            List.of(
                new ExportColumnRule(
                    "action", ExportColumnRule.CLEAR, null, ExportColumnRule.PRESENT))),
        List.of("action"),
        request,
        Map.of("pageSize", 20),
        new LegacyExportArtifactFacts.ArtifactScope(
            new LegacyArtifactScope(null, null, null), null, null, null),
        objectKey,
        "tenant-" + tenant + "-export-" + jobId,
        "action\r\nkept-1\r\n".getBytes(StandardCharsets.UTF_8),
        1);
  }

  private ResolvedDefinition definition(long tenant) {
    QueryDefinition entity = new QueryDefinition();
    entity.setId(5L);
    entity.setTenantId(tenant);
    entity.setVersion(0L);
    entity.setQueryKey("audit");
    entity.setSourceKind("JPA");
    entity.setSourceRef("audit-logs");
    entity.setStatus("PUBLISHED");
    entity.setExportAllowed(true);
    entity.setDefinitionJson("{\"fields\":[\"action\"]}");
    return ResolvedDefinition.of(entity);
  }

  private int factRows(long jobId) {
    return jdbc.queryForObject(
        "SELECT COUNT(*) FROM legacy_export_artifact_facts WHERE export_job_id=?",
        Integer.class,
        jobId);
  }

  /** Database epoch seconds: the independent truth for a TIMESTAMP, never a second offset read. */
  private long epochSeconds(String table, String column, long jobId) {
    String key = "export_jobs".equals(table) ? "id" : "export_job_id";
    Long value =
        jdbc.queryForObject(
            "SELECT UNIX_TIMESTAMP(" + column + ") FROM " + table + " WHERE " + key + "=?",
            Long.class,
            jobId);
    assertThat(value).isNotNull();
    return value;
  }

  private static void await(CountDownLatch latch) {
    try {
      assertThat(latch.await(30, TimeUnit.SECONDS)).isTrue();
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new AssertionError("interrupted while controlling the MySQL completion race", e);
    }
  }

  private static String testUrl() {
    return adminUrl.replaceFirst("^(jdbc:mysql://[^/]+)/[^?]*(\\?.*)?$", "$1/" + schema + "$2")
        + (adminUrl.contains("?") ? "&" : "?")
        + "connectionTimeZone=UTC&forceConnectionTimeZoneToSession=true"
        + "&sessionVariables=time_zone='%2B00:00'";
  }
}
