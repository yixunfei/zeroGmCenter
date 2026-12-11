package com.gmweb.support;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.DriverManager;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.boot.test.mock.mockito.SpyBean;

/** Same real authorization/transaction/HTTP contract, plus an actual V92 upgrade on isolated MySQL. */
@EnabledIfEnvironmentVariable(named = "GM_SUPPORT_MYSQL", matches = ".+")
class SupportTicketMysqlTest extends SupportTicketHttpTest {
  @SpyBean SupportTicketStore tracedStore;
  @DynamicPropertySource static void database(DynamicPropertyRegistry properties) throws Exception {
    var config = new ObjectMapper().readTree(Files.readString(Path.of(System.getenv("GM_SUPPORT_MYSQL"))));
    String adminUrl = config.path("url").asText();
    String username = config.path("username").asText();
    String password = Files.readString(Path.of(config.path("passwordFile").asText())).trim();
    String schema = "support_v93_case_" + java.util.UUID.randomUUID().toString().replace("-", "").substring(0, 12);
    try (var connection = DriverManager.getConnection(adminUrl, username, password); var statement = connection.createStatement()) {
      statement.execute("CREATE DATABASE " + schema + " CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci");
      statement.execute("GRANT SELECT,INSERT,UPDATE,TRIGGER,EXECUTE ON " + schema + ".* TO 'gm_identity_def'@'%'");
    }
    System.out.println("support-v93-isolated-schema=" + schema);
    int slash = adminUrl.indexOf('/', "jdbc:mysql://".length());
    int query = adminUrl.indexOf('?', slash);
    String url = adminUrl.substring(0, slash + 1) + schema + (query < 0 ? "" : adminUrl.substring(query));
    Flyway.configure().dataSource(url, username, password).locations("classpath:db/migration", "classpath:db/vendor/mysql")
        .target("92").load().migrate();
    try (var connection = DriverManager.getConnection(url, username, password); var statement = connection.createStatement()) {
      statement.executeUpdate("INSERT INTO players(tenant_id,account_id,nickname,status,level,gold) VALUES(1,'support-upgrade-proof','升级保留','ACTIVE',7,42)");
      statement.executeUpdate("INSERT INTO users(username,tenant_id,password,role,enabled) VALUES('support-upgrade-user',1,'unused','VIEWER',TRUE)");
      statement.executeUpdate("INSERT INTO payment_transactions(tenant_id,transaction_id,player_id,amount,currency,status,transaction_time) VALUES(1,'support-upgrade-order','support-upgrade-proof',12.3400,'CNY','SUCCESS',CURRENT_TIMESTAMP)");
      statement.executeUpdate("INSERT INTO operation_tasks(tenant_id,operation_kind,status,target_count,operator_name,command_key,total_items,failed_items,succeeded_items,attempt_count,max_attempts) VALUES(1,'COMMAND','MANUAL_REVIEW',1,'support-upgrade-user','support-upgrade-command',1,0,0,0,3)");
    }
    properties.add("spring.datasource.url", () -> url);
    properties.add("spring.datasource.username", () -> username);
    properties.add("spring.datasource.password", () -> password);
  }

  @Test void upgradeRetainsV92PlayerAndAddsTenantPermissionsAndTables() {
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM flyway_schema_history WHERE version='93' AND success=1", Integer.class)).isEqualTo(1);
    assertThat(jdbc.queryForObject("SELECT gold FROM players WHERE account_id='support-upgrade-proof'", Long.class)).isEqualTo(42L);
    assertThat(jdbc.queryForObject("SELECT role FROM users WHERE username='support-upgrade-user'", String.class)).isEqualTo("VIEWER");
    assertThat(jdbc.queryForObject("SELECT amount FROM payment_transactions WHERE transaction_id='support-upgrade-order'", java.math.BigDecimal.class)).isEqualByComparingTo("12.3400");
    assertThat(jdbc.queryForObject("SELECT status FROM operation_tasks WHERE command_key='support-upgrade-command'", String.class)).isEqualTo("MANUAL_REVIEW");
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM permissions WHERE permission_key IN ('support:read','support:write')", Integer.class)).isEqualTo(2);
  }

  @Test void distinctCreatorsCanCreateAtTheSameTimeWithoutGapLockDeadlock() throws Exception {
    var second = new com.gmweb.model.User(); second.setTenantId(tenant); second.setUsername(actor + "-peer");
    second.setRole(actor); second.setPassword("unused"); users.saveAndFlush(second);
    var arrived = new java.util.concurrent.CountDownLatch(2);
    var release = new java.util.concurrent.CountDownLatch(1);
    org.mockito.Mockito.doAnswer(invocation -> {
      arrived.countDown();
      if (!release.await(15, java.util.concurrent.TimeUnit.SECONDS)) throw new IllegalStateException("Insert barrier timed out");
      return invocation.callRealMethod();
    }).when(tracedStore).create(org.mockito.ArgumentMatchers.anyLong(), org.mockito.ArgumentMatchers.anyLong(),
        org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.anyString(),
        org.mockito.ArgumentMatchers.anyLong(), org.mockito.ArgumentMatchers.nullable(Long.class), org.mockito.ArgumentMatchers.nullable(Long.class),
        org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.any(java.time.Instant.class));
    var pool = java.util.concurrent.Executors.newFixedThreadPool(2);
    try {
      var first = pool.submit(() -> createAs(actor));
      var peer = pool.submit(() -> createAs(second.getUsername()));
      assertThat(arrived.await(15, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
      release.countDown();
      assertThat(first.get(20, java.util.concurrent.TimeUnit.SECONDS)).isNotEqualTo(peer.get(20, java.util.concurrent.TimeUnit.SECONDS));
      assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM support_tickets", Integer.class)).isEqualTo(2);
    } finally {
      release.countDown(); pool.shutdownNow();
      assertThat(pool.awaitTermination(10, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
    }
  }

  private String createAs(String username) {
    com.gmweb.security.TenantContext.set(tenant);
    var authentication = new org.springframework.security.authentication.UsernamePasswordAuthenticationToken(username, "unused", java.util.List.of());
    authentication.setDetails(tenant);
    org.springframework.security.core.context.SecurityContextHolder.getContext().setAuthentication(authentication);
    try {
      return service.create(new SupportTicketRequests.Create(Long.toString(player.getId()), null, null, "并行工单", ""), "distinct-creator-001").ticket().id();
    } finally {
      com.gmweb.security.TenantContext.clear(); org.springframework.security.core.context.SecurityContextHolder.clearContext();
    }
  }
}
