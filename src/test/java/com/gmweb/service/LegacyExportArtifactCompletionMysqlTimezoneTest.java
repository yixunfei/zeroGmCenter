package com.gmweb.service;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.gmweb.model.ExportJob;
import com.gmweb.model.LegacyExportArtifactFact;
import com.gmweb.model.QueryDefinition;
import com.gmweb.platform.ObjectStore;
import com.gmweb.repo.DataSourceRepository;
import com.gmweb.repo.ExportJobRepository;
import com.gmweb.repo.LegacyExportArtifactFactRepository;
import com.gmweb.security.AuthorizationService;
import com.gmweb.security.TenantContext;
import jakarta.persistence.EntityManager;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.transaction.annotation.Transactional;

/**
 * Real MySQL gate for the instants the completion SQL writes while the physical session runs on a
 * supported fixed offset ({@code +08:00}) instead of UTC.
 *
 * <p>The driver still assumes {@code connectionTimeZone=UTC}, exactly the accepted combination that
 * exposed the original skew. Every assertion compares against {@code UNIX_TIMESTAMP}, which is the
 * database epoch and therefore an independent truth, never a second value read with the same
 * offset.
 */
@SpringBootTest(
    properties = {
      "spring.jpa.hibernate.ddl-auto=validate",
      "app.data-platform.worker.enabled=false",
      "app.worker.scheduling.enabled=false",
      "spring.datasource.hikari.maximum-pool-size=8",
      "spring.datasource.hikari.connection-timeout=10000",
      "app.platform.export.download-ttl-seconds=900"
    })
@EnabledIfEnvironmentVariable(named = "GM_PLATFORM_MYSQL", matches = ".+")
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class LegacyExportArtifactCompletionMysqlTimezoneTest {
  private static String adminUrl;
  private static String adminUser;
  private static String adminPassword;
  private static String schema;

  @Autowired ExportJobService service;
  @Autowired LegacyExportArtifactCompletionService completion;
  @Autowired LegacyExportArtifactFactory factory;
  @Autowired LegacyExportArtifactFactRepository factRepository;
  @Autowired ExportJobRepository jobs;
  @Autowired JdbcTemplate jdbc;
  @Autowired ObjectMapper json;
  @Autowired EntityManager entityManager;
  @Autowired PlatformTransactionManager transactionManager;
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
    schema = "H20_ACTZ_" + Long.toUnsignedString(System.nanoTime(), 36);
    try (Connection connection = DriverManager.getConnection(adminUrl, adminUser, adminPassword);
        Statement statement = connection.createStatement()) {
      statement.executeUpdate("CREATE SCHEMA `" + schema + "` CHARACTER SET utf8mb4");
    }
    properties.add("spring.datasource.url", LegacyExportArtifactCompletionMysqlTimezoneTest::testUrl);
    properties.add("spring.datasource.username", () -> adminUser);
    properties.add("spring.datasource.password", () -> adminPassword);
  }

  @BeforeEach
  void clean() {
    TenantContext.set(tenant());
    jdbc.update("DELETE FROM legacy_export_artifact_facts");
    jdbc.update("DELETE FROM export_jobs");
  }

  @AfterEach
  void clear() {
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
  void aFixedOffsetSessionKeepsEverySqlWrittenInstantOnTheDatabaseEpoch() throws Exception {
    assertThat(jdbc.queryForObject("SELECT @@session.time_zone", String.class))
        .as("the accepted fixed offset, not the driver's UTC assumption")
        .isEqualTo("+08:00");
    long tenant = tenant();
    long jobId = runningJob(tenant);
    LegacyExportArtifactDraft draft = draft(tenant, jobId, "exports/" + tenant + "/" + jobId + ".csv");

    ExportJob completed = completion.complete(tenant, jobId, draft, "token-offset");

    LegacyExportArtifactFact facts =
        factRepository.findByTenantIdAndExportJobId(tenant, jobId).orElseThrow();
    long tokenEpoch = epochSeconds("export_jobs", "token_expires_at", jobId);
    long updatedEpoch = epochSeconds("export_jobs", "updated_at", jobId);
    long generatedEpoch = epochSeconds("legacy_export_artifact_facts", "generated_at", jobId);

    assertThat(completed.getTokenExpiresAt().getEpochSecond())
        .as("the returned entity carries the database deadline, not a wall clock")
        .isEqualTo(tokenEpoch);
    assertThat(completed.getUpdatedAt().getEpochSecond()).isEqualTo(updatedEpoch);
    assertThat(facts.getGeneratedAt().getEpochSecond()).isEqualTo(generatedEpoch);

    ExportJob reread = jobs.findByTenantIdAndId(tenant, jobId).orElseThrow();
    assertThat(reread.getTokenExpiresAt().getEpochSecond())
        .as("a new transaction reads the same instant")
        .isEqualTo(tokenEpoch);
    assertThat(reread.getUpdatedAt().getEpochSecond()).isEqualTo(updatedEpoch);
    JsonNode node = json.readTree(json.writeValueAsString(reread));
    assertThat(Instant.parse(node.path("tokenExpiresAt").asText()).getEpochSecond())
        .as("the JSON contract carries the same instant")
        .isEqualTo(tokenEpoch);

    assertThat(Duration.between(facts.getGeneratedAt(), reread.getTokenExpiresAt()).getSeconds())
        .as("the configured 900s lifetime is measured between two database instants")
        .isBetween(899L, 906L);

    // Contrast: the default driver conversion is exactly what an unannotated Instant field used.
    // Keeping it in the test proves the session really is +08 and that the annotation, not the
    // fixture, is what puts the entity on the database epoch.
    Instant driverRead =
        jdbc.queryForObject(
                "SELECT token_expires_at FROM export_jobs WHERE id=?", Timestamp.class, jobId)
            .toInstant();
    assertThat(driverRead.getEpochSecond() - tokenEpoch)
        .as("an unannotated read would sit one full session offset above the database epoch")
        .isEqualTo(28_800L);
  }

  @Test
  void approvalCreatedAtMatchesJpaAndJsonOnSupportedFixedOffsets() {
    assertApprovalCreatedAt("+00:00");
    assertApprovalCreatedAt("+08:00");
  }

  private void assertApprovalCreatedAt(String sessionZone) {
    new TransactionTemplate(transactionManager)
        .executeWithoutResult(
            status -> {
              jdbc.execute("SET time_zone='" + sessionZone + "'");
              try {
                long tenant = tenant();
                Instant createdAt = Instant.parse("2025-01-02T03:04:05.123456Z");
                ExportJob job = new ExportJob();
                job.setTenantId(tenant);
                job.setQueryKey("audit");
                job.setQueryJson("{}");
                job.setStatus(ExportJob.PENDING_APPROVAL);
                job.setApprovalState("PENDING");
                job.setRequestedBy("owner");
                job.setCreatedAt(createdAt);
                job.setUpdatedAt(createdAt);
                long jobId = jobs.saveAndFlush(job).getId();
                entityManager.clear();
                ExportJob approved = service.approve(jobId, true, "reviewer");
                entityManager.flush();
                entityManager.clear();
                ExportJob reread = jobs.findByTenantIdAndId(tenant, jobId).orElseThrow();
                long storedEpoch = epochSeconds("export_jobs", "created_at", jobId);

                assertThat(approved.getCreatedAt()).isEqualTo(reread.getCreatedAt());
                assertThat(storedEpoch).isEqualTo(createdAt.getEpochSecond());
                assertThat(reread.getCreatedAt().getEpochSecond()).isEqualTo(storedEpoch);
                assertThat(jsonInstant(approved, "createdAt")).isEqualTo(reread.getCreatedAt());
                assertThat(jsonInstant(reread, "createdAt")).isEqualTo(reread.getCreatedAt());
                assertThat(approved.getUpdatedAt()).isEqualTo(reread.getUpdatedAt());
                assertThat(jsonInstant(approved, "updatedAt")).isEqualTo(reread.getUpdatedAt());
              } finally {
                jdbc.execute("SET time_zone='+08:00'");
              }
            });
  }

  private Instant jsonInstant(ExportJob job, String property) {
    try {
      return Instant.parse(json.readTree(json.writeValueAsString(job)).path(property).asText());
    } catch (Exception e) {
      throw new AssertionError("cannot read serialized " + property, e);
    }
  }

  @Test
  void ordinarySavesAndTheDownloadCounterDoNotMoveTheDeadline() {
    long tenant = tenant();
    long jobId = runningJob(tenant);
    completion.complete(tenant, jobId, draft(tenant, jobId, "exports/stable.csv"), "token-stable");
    long tokenEpoch = epochSeconds("export_jobs", "token_expires_at", jobId);

    ExportJob ordinary = jobs.findByTenantIdAndId(tenant, jobId).orElseThrow();
    ordinary.setRowCount(7);
    jobs.saveAndFlush(ordinary);
    assertThat(epochSeconds("export_jobs", "token_expires_at", jobId))
        .as("an ordinary business save rewrites every column, so the deadline must round-trip")
        .isEqualTo(tokenEpoch);

    ExportJob download = jobs.findByTenantIdAndId(tenant, jobId).orElseThrow();
    download.setDownloadCount(download.getDownloadCount() + 1);
    download.setUpdatedAt(Instant.now());
    jobs.saveAndFlush(download);

    assertThat(epochSeconds("export_jobs", "token_expires_at", jobId)).isEqualTo(tokenEpoch);
    assertThat(jobs.findByTenantIdAndId(tenant, jobId).orElseThrow().getTokenExpiresAt().getEpochSecond())
        .isEqualTo(tokenEpoch);
    assertThat(epochSeconds("export_jobs", "updated_at", jobId))
        .as("the Java-written updated_at keeps its own instant")
        .isBetween(Instant.now().getEpochSecond() - 30, Instant.now().getEpochSecond() + 30);
  }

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
        Map.of("page", 0),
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

  private static String testUrl() {
    return adminUrl.replaceFirst("^(jdbc:mysql://[^/]+)/[^?]*(\\?.*)?$", "$1/" + schema + "$2")
        + (adminUrl.contains("?") ? "&" : "?")
        + "connectionTimeZone=UTC&sessionVariables=time_zone='%2B08:00'";
  }
}
