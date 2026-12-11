package com.gmweb.service;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.gmweb.model.ExportJob;
import com.gmweb.service.LegacyExportDownloadLocator.*;
import com.gmweb.service.LegacyExportDownloadPreparationService.*;
import com.gmweb.testsupport.MysqlApprovalUserFixture;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.*;
import java.time.Instant;
import javax.sql.DataSource;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionTemplate;

/** Narrow real MySQL P gate; uses a unique schema, real owners and no background test threads. */
@SpringBootTest(properties = {
    "spring.jpa.hibernate.ddl-auto=validate", "app.data-platform.worker.enabled=false",
    "app.worker.scheduling.enabled=false",
    "spring.datasource.hikari.maximum-pool-size=6",
    "spring.datasource.hikari.connection-timeout=10000"
})
@EnabledIfEnvironmentVariable(named = "GM_PLATFORM_MYSQL", matches = ".+")
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class LegacyExportDownloadPreparationMysqlTest extends LegacyDownloadPreparationFixture {
  private static String adminUrl;
  private static String adminUser;
  private static String adminPassword;
  private static String schema;
  private static boolean fixtureGranted;

  @DynamicPropertySource
  static void database(DynamicPropertyRegistry properties) throws Exception {
    var descriptor = new ObjectMapper().readTree(Files.readString(
        Path.of(System.getenv("GM_PLATFORM_MYSQL"))));
    adminUrl = descriptor.path("url").asText();
    adminUser = descriptor.path("username").asText();
    adminPassword = Files.readString(Path.of(descriptor.path("passwordFile").asText())).trim();
    schema = "H20_DP_" + Long.toUnsignedString(System.nanoTime(), 36);
    try (Connection connection = DriverManager.getConnection(adminUrl, adminUser, adminPassword);
        Statement statement = connection.createStatement()) {
      statement.executeUpdate("CREATE SCHEMA `" + schema + "` CHARACTER SET utf8mb4");
    }
    properties.add("spring.datasource.url", LegacyExportDownloadPreparationMysqlTest::testUrl);
    properties.add("spring.datasource.username", () -> adminUser);
    properties.add("spring.datasource.password", () -> adminPassword);
  }

  private static String testUrl() {
    return adminUrl.replaceFirst("^(jdbc:mysql://[^/]+)/[^?]*(\\?.*)?$", "$1/" + schema + "$2")
        + (adminUrl.contains("?") ? "&" : "?")
        + "connectionTimeZone=UTC&forceConnectionTimeZoneToSession=true"
        + "&sessionVariables=time_zone='%2B00:00'";
  }

  @BeforeAll
  static void grantUserTriggers(@Autowired DataSource dataSource) throws Exception {
    MysqlApprovalUserFixture.grant(dataSource, schema);
    fixtureGranted = true;
  }

  @AfterAll
  static void cleanupSchema() throws Exception {
    if (schema == null) return;
    try (Connection connection = DriverManager.getConnection(adminUrl, adminUser, adminPassword)) {
      MysqlApprovalUserFixture.dropSchema(connection, schema, fixtureGranted);
      try (var query = connection.prepareStatement(
          "SELECT COUNT(*) FROM information_schema.schemata WHERE schema_name=?")) {
        query.setString(1, schema);
        try (ResultSet rows = query.executeQuery()) {
          assertThat(rows.next()).isTrue();
          assertThat(rows.getInt(1)).as("per-run schema cleaned").isZero();
        }
      }
    }
    System.out.println("PREPARE_MYSQL schema cleanup verified");
  }

  @Test
  void idAndTokenAreEquivalentAndMappedInstantsRoundTrip() {
    unchanged(() -> {
      var byId = prepare();
      var byToken = preparation.prepare(1L, new ByToken(job.getDownloadToken()));
      assertThat(byToken).usingRecursiveComparison().isEqualTo(byId);
      assertThat(byId.tokenExpiresAt()).isEqualTo(job.getTokenExpiresAt());
      ExportJob reread = jobs.findByTenantIdAndId(1L, job.getId()).orElseThrow();
      assertThat(reread.getUpdatedAt()).isEqualTo(job.getUpdatedAt());
      assertEpoch("token_expires_at", byId.tokenExpiresAt());
      assertEpoch("updated_at", reread.getUpdatedAt());
    });
    assertThat(steps).containsExactly("lock", "facts", "policy", "subject",
        "lock", "facts", "policy", "subject");
    assertThat(completions).containsExactly(TransactionSynchronization.STATUS_COMMITTED,
        TransactionSynchronization.STATUS_COMMITTED);
    for (String token : new String[]{job.getDownloadToken().toLowerCase(), job.getDownloadToken() + " "})
      unchanged(() -> assertThatThrownBy(() -> preparation.prepare(1L, new ByToken(token)))
          .isExactlyInstanceOf(IllegalArgumentException.class).hasMessage("Download not found"));
  }

  @Test
  void expiryCommitsOutsideAnOuterRollbackAndOnlyChangesTwoColumns() {
    job.setTokenExpiresAt(Instant.parse("2020-01-02T03:04:05Z"));
    jobs.saveAndFlush(job);
    Instant before = Instant.now().minusSeconds(1);
    effects(() -> {
      new TransactionTemplate(transactions).executeWithoutResult(outer -> {
        assertThatThrownBy(() -> preparation.prepare(1L, new ByToken(job.getDownloadToken())))
            .isExactlyInstanceOf(TokenExpired.class);
        assertThat(completions).containsExactly(TransactionSynchronization.STATUS_COMMITTED);
        outer.setRollbackOnly();
      });
      ExportJob reread = new TransactionTemplate(transactions).execute(tx ->
          jobs.findByTenantIdAndId(1L, job.getId()).orElseThrow());
      assertThat(reread.getStatus()).isEqualTo(ExportJob.EXPIRED);
      assertThat(reread.getTokenExpiresAt()).isEqualTo(job.getTokenExpiresAt());
      assertThat(reread.getUpdatedAt()).isBetween(before, Instant.now().plusSeconds(1));
      assertEpoch("updated_at", reread.getUpdatedAt());
      assertEpoch("token_expires_at", reread.getTokenExpiresAt());
    }, true);
    verifyNoInteractions(reader, policy, subject);
  }

  @Test
  void rowLockConflictsAndReleasesForBothLocatorsWithoutLockingAnotherTenant() throws Exception {
    ExportJob unrelated = new ExportJob();
    unrelated.setTenantId(2L); unrelated.setQueryKey("foreign");
    unrelated.setDownloadToken("foreign-token");
    unrelated = jobs.saveAndFlush(unrelated);
    long otherId = unrelated.getId();
    unchanged(() -> assertThatThrownBy(() -> preparation.prepare(1L, new ById(otherId)))
        .isExactlyInstanceOf(IllegalArgumentException.class).hasMessage("Download not found"));
    unchanged(() -> assertThatThrownBy(() -> preparation.prepare(1L, new ByToken("foreign-token")))
        .isExactlyInstanceOf(IllegalArgumentException.class).hasMessage("Download not found"));
    try (var connection = dedicatedConnection()) {
      connection.setAutoCommit(false);
      try (var statement = connection.createStatement()) { statement.execute("SET innodb_lock_wait_timeout=1"); }
      doAnswer(call -> {
        mark("facts");
        assertThat(connection).isNotSameAs(pConnection);
        contender(connection, 2L, otherId);
        connection.rollback();
        assertThatThrownBy(() -> contender(connection, 1L, job.getId()))
            .isInstanceOf(SQLException.class).satisfies(error ->
                assertThat(((SQLException) error).getErrorCode()).isEqualTo(1205));
        connection.rollback();
        return call.callRealMethod();
      }).when(reader).read(anyLong(), any());
      try {
        for (var locator : java.util.List.of(new ById(job.getId()), new ByToken(job.getDownloadToken()))) {
          unchanged(() -> preparation.prepare(1L, locator));
          contender(connection, 1L, job.getId());
          connection.rollback();
        }
      } finally { connection.rollback(); }
    }
    System.out.println("PREPARE_MYSQL both locators: target timeout 1205, other tenant free, post-P lock acquired");
  }

  private void assertEpoch(String column, Instant expected) {
    var epoch = jdbc.queryForObject(
        "SELECT UNIX_TIMESTAMP(" + column + ") FROM export_jobs WHERE tenant_id=1 AND id=?",
        java.math.BigDecimal.class, job.getId());
    assertThat(epoch).isEqualByComparingTo(java.math.BigDecimal.valueOf(expected.getEpochSecond())
        .add(java.math.BigDecimal.valueOf(expected.getNano(), 9)));
  }
}
