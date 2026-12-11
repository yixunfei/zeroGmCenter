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
class LegacyExportDownloadReceiptMysqlTest extends LegacyDownloadReceiptFixture {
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
    schema = "H20_DR_" + Long.toUnsignedString(System.nanoTime(), 36);
    try (Connection connection = DriverManager.getConnection(adminUrl, adminUser, adminPassword);
        Statement statement = connection.createStatement()) {
      statement.executeUpdate("CREATE SCHEMA `" + schema + "` CHARACTER SET utf8mb4");
    }
    properties.add("spring.datasource.url", LegacyExportDownloadReceiptMysqlTest::testUrl);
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

  @Test void currentLockAndTimeRoundTrip() throws Exception {
    var p = prepare();
    try (var connection = dedicatedConnection()) {
      connection.setAutoCommit(false);
      try (var statement = connection.createStatement()) { statement.execute("SET innodb_lock_wait_timeout=1"); }
      doAnswer(call -> {
        assertThatThrownBy(() -> contender(connection, 1L, job.getId()))
            .isInstanceOf(SQLException.class).satisfies(error ->
                assertThat(((SQLException)error).getErrorCode()).isEqualTo(1205));
        connection.rollback();
        return call.callRealMethod();
      }).when(reader).read(anyLong(), any());
      receipt.record(p);
      contender(connection, 1L, job.getId()); connection.rollback();
    }
    var epoch = jdbc.queryForObject("SELECT UNIX_TIMESTAMP(token_expires_at) FROM export_jobs WHERE id=?",
        java.math.BigDecimal.class, job.getId());
    assertThat(epoch).isEqualByComparingTo(java.math.BigDecimal.valueOf(p.tokenExpiresAt().getEpochSecond()));
    var instant = java.time.Instant.parse("2020-02-03T04:05:06Z");
    doReturn(instant).when(receipt).currentTime();
    jdbc.update("UPDATE export_jobs SET token_expires_at=NULL WHERE id=?", job.getId());
    assertThatThrownBy(() -> receipt.record(p)).isInstanceOf(LegacyExportDownloadReceiptService.TokenExpired.class);
    assertThat(jobs.findByTenantIdAndId(1L, job.getId()).orElseThrow().getUpdatedAt()).isEqualTo(instant);
    var updated = jdbc.queryForObject("SELECT UNIX_TIMESTAMP(updated_at) FROM export_jobs WHERE id=?",
        java.math.BigDecimal.class, job.getId());
    assertThat(updated).isEqualByComparingTo(java.math.BigDecimal.valueOf(instant.getEpochSecond()));
  }}


