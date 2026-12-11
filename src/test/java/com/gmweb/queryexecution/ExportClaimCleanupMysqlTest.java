package com.gmweb.queryexecution;

import static org.assertj.core.api.Assertions.assertThat;

import com.gmweb.queryexecution.approval.ApprovalState;
import com.gmweb.routing.DatasetQueryPlanner;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * MySQL 领取/清扫有限场景（H20-EXPORT-APPROVAL-CLAIM-CLEANUP / R1 D01）：在真实 MySQL 上
 * 回答——（1）§9.3 候选 SQL（UTC_TIMESTAMP(6) 谓词）两合法审批态正例、到期/PENDING/
 * 过期 RUNNING 反例；（2）A4 锁内截止以 DB 时钟裁决为 FAILED+EXPIRED 唯一审计；
 * （3）A5 按截止行 CANCELLED+唯一审计；（4）A6② 到期失效 FAILED+EXPIRED。截止值一律用
 * DATE_ADD/DATE_SUB(UTC_TIMESTAMP(6),...) 在数据库时钟上构造，避免容器与 JVM 时钟漂移。
 * 不做吞吐/压力/长测；候选与截止的完整正反例矩阵在 H2（ExportApprovalClaimCandidatesTest
 * 等）覆盖，本类只取关键谓词样本。
 *
 * <p>Use GM_PLATFORM_MYSQL to select a dedicated MySQL test instance.
 */
@SpringBootTest(properties = {
    "app.worker.scheduling.enabled=false",
    "app.auth.rate-limit=1000", "app.data-platform.worker.enabled=false",
    "app.data-platform.export.max-rows=500", "app.data-platform.export.daily-rows=600",
    "app.data-platform.export.max-bytes=4096",
    "spring.jpa.hibernate.ddl-auto=validate"})
@EnabledIfEnvironmentVariable(named = "GM_PLATFORM_MYSQL", matches = ".+")
class ExportClaimCleanupMysqlTest {
  static final String SCHEMA =
      "H20_CC_D03_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
  static final String RULES = "policy-test-v1";
  static final String FINGERPRINT = "0123456789abcdef".repeat(4);

  @DynamicPropertySource
  static void properties(DynamicPropertyRegistry registry) throws Exception {
    var descriptor = Path.of(System.getenv("GM_PLATFORM_MYSQL"));
    if (!Files.exists(descriptor)) {
      throw new IllegalStateException("MySQL descriptor JSON 不存在: " + descriptor);
    }
    var node = com.fasterxml.jackson.databind.json.JsonMapper.builder().build().readTree(descriptor.toFile());
    String adminUrl = node.get("url").asText();
    String username = node.get("username").asText();
    String password = Files.readString(Path.of(node.get("passwordFile").asText())).trim();
    try (var connection = java.sql.DriverManager.getConnection(adminUrl, username, password);
        var statement = connection.createStatement()) {
      statement.execute("CREATE SCHEMA IF NOT EXISTS `" + SCHEMA + "`");
    }
    String url =
        adminUrl.replaceFirst("^(jdbc:mysql://[^/]+)/[^?]*(\\?.*)?$", "$1/" + SCHEMA + "$2");
    registry.add("spring.datasource.url", () -> url);
    registry.add("spring.datasource.username", () -> username);
    registry.add("spring.datasource.password", () -> password);
    registry.add("spring.flyway.schemas", () -> SCHEMA);
    registry.add("spring.flyway.create-schemas", () -> "true");
    registry.add("app.data-platform.export.directory", () -> "target/export-claim-cleanup-mysql-d03");
  }

  @AfterAll
  static void dropSchema() throws Exception {
    var descriptor = Path.of(System.getenv("GM_PLATFORM_MYSQL"));
    var node = com.fasterxml.jackson.databind.json.JsonMapper.builder().build().readTree(descriptor.toFile());
    String adminUrl = node.get("url").asText();
    String username = node.get("username").asText();
    String password = Files.readString(Path.of(node.get("passwordFile").asText())).trim();
    try (var connection = java.sql.DriverManager.getConnection(adminUrl, username, password);
        var statement = connection.createStatement()) {
      statement.execute("DROP SCHEMA IF EXISTS `" + SCHEMA + "`");
    }
  }

  @Autowired DatasetJobRepository jobs;
  @Autowired JdbcTemplate jdbc;
  @Autowired DatasetJobStore store;
  @Autowired DatasetJobApprovalSql sql;
  @Autowired ExportApprovalPendingTimeoutService pendingTimeouts;
  @Autowired ExportApprovalStaleCleanupService staleCleanups;
  @Autowired PlatformTransactionManager transactionManager;
  @Autowired TransactionTemplate outer;
  @MockBean DatasetQueryPlanner planner;
  @MockBean DatasetStreamFactory factory;

  @BeforeEach
  void cleanTables() {
    jdbc.update("delete from audit_logs");
    jdbc.update("delete from dataset_export_usage");
    jobs.deleteAll();
  }

  @Test void mysqlClaimCandidatesFollowDbClockPredicates() {
    long approved = frozenJob(ApprovalState.APPROVED, "DATE_ADD(UTC_TIMESTAMP(6), INTERVAL 1 HOUR)");
    long notRequired = frozenJob(ApprovalState.NOT_REQUIRED, null);
    long expiredApproved = frozenJob(ApprovalState.APPROVED, "DATE_SUB(UTC_TIMESTAMP(6), INTERVAL 1 MINUTE)");
    long pending = pendingJob("DATE_ADD(UTC_TIMESTAMP(6), INTERVAL 1 HOUR)");
    long expiredRunning = frozenJob(ApprovalState.PENDING, null);
    jdbc.update(
        "update dataset_execution_jobs set status='RUNNING', lease_token='dead',"
            + " lease_until=DATE_SUB(UTC_TIMESTAMP(6), INTERVAL 1 MINUTE) where id=?",
        expiredRunning);
    assertThat(sql.claimableIds(RULES, 10))
        .containsExactly(approved, notRequired, expiredRunning)
        .doesNotContain(expiredApproved, pending);
  }

  @Test void mysqlA4FailsExpiredApprovedInsideClaimLockOnDbClock() {
    long id = frozenJob(ApprovalState.APPROVED, "DATE_ADD(UTC_TIMESTAMP(6), INTERVAL 1 HOUR)");
    jdbc.update(
        "update dataset_execution_jobs set approval_valid_until=DATE_SUB(UTC_TIMESTAMP(6),"
            + " INTERVAL 1 MINUTE) where id=?",
        id); // 候选后截止（锁内重判）
    assertThat(store.claim(id)).isNull();
    var row = row(id);
    assertThat(row.get("status")).isEqualTo("FAILED");
    assertThat(row.get("failure")).isEqualTo("批准已过期");
    assertThat(row.get("finished_at")).isNotNull();
    assertThat(auditCount("EXPORT_APPROVAL_EXPIRED")).isEqualTo(1);
  }

  @Test void mysqlLegalApprovedIsClaimedAndKeepsFrozenFacts() {
    long id = frozenJob(ApprovalState.APPROVED, "DATE_ADD(UTC_TIMESTAMP(6), INTERVAL 1 HOUR)");
    var claimed = store.claim(id);
    assertThat(claimed).isNotNull();
    assertThat(claimed.getStatus()).isEqualTo("RUNNING");
    assertThat(claimed.getLeaseToken()).isNotBlank();
    assertThat(claimed.getAttempts()).isEqualTo(1);
    assertThat(auditCount("EXPORT_APPROVAL_EXPIRED")).isZero();
    assertThat(auditCount("EXPORT_APPROVAL_STALE")).isZero();
  }

  @Test void mysqlA5CancelsExpiredPendingOnDbClock() {
    long id = pendingJob("DATE_SUB(UTC_TIMESTAMP(6), INTERVAL 1 MINUTE)");
    assertThat(pendingTimeouts.sweep()).isEqualTo(1);
    var row = row(id);
    assertThat(row.get("status")).isEqualTo("CANCELLED");
    assertThat(row.get("failure")).isEqualTo("审批待决超时");
    assertThat(row.get("approval_state")).isEqualTo("PENDING");
    assertThat(auditCount("EXPORT_APPROVAL_PENDING_TIMEOUT")).isEqualTo(1);
    assertThat(pendingTimeouts.sweep()).isZero(); // 重入零行零事件
    assertThat(auditCount("EXPORT_APPROVAL_PENDING_TIMEOUT")).isEqualTo(1);
  }

  @Test void mysqlA6FailsExpiredApprovedOnDbClock() {
    long id = frozenJob(ApprovalState.APPROVED, "DATE_SUB(UTC_TIMESTAMP(6), INTERVAL 1 MINUTE)");
    assertThat(staleCleanups.sweep()).isEqualTo(1);
    var row = row(id);
    assertThat(row.get("status")).isEqualTo("FAILED");
    assertThat(row.get("failure")).isEqualTo("批准已过期");
    assertThat(row.get("lease_token")).isNull();
    assertThat(auditCount("EXPORT_APPROVAL_EXPIRED")).isEqualTo(1);
    assertThat(auditCount("EXPORT_APPROVAL_STALE")).isZero();
  }

  /**
   * H20-CLAIM-CLEANUP-SCAN-STATUS-01（R2）：真实 MySQL 扫描集合断言——非 QUEUED（历史终态
   * NOT_REQUIRED+NULL 事实 / RUNNING 归恢复分支）不占名额；三分支 QUEUED 仍扫到；成功后
   * 不再入集合。UTC 时钟由 DATE_ADD/DATE_SUB 表达，不用客户端时钟解释。
   */
  /**
   * R3 零行竞争（A5，MySQL 同构）：外层事务托管 QUEUED+PENDING 旧快照（RR 一致读），
   * 独立事务胜者 A5 终态化并提交；外层再调同一服务得 0 行，旧托管实体 setName 后 flush——
   * refresh(PESSIMISMIC_WRITE) 锁定当前读在 RR 下必须读到已提交 CANCELLED，协调后 flush
   * 保留胜者终态/审批轴/清租约与调用方 name，0 行不写自身事件。H2 默认隔离与 MySQL RR
   * 不同，本用例不能以 H2 代替。
   */
  @Test void mysqlA5ZeroRowRaceKeepsWinnerTerminalStateAndCallerChange() {
    long id = pendingJob("DATE_SUB(UTC_TIMESTAMP(6), INTERVAL 1 MINUTE)");
    TransactionTemplate winner = requiresNew();
    outer.execute(status -> {
      DatasetJob stale = jobs.findById(id).orElseThrow();
      assertThat(Boolean.TRUE.equals(winner.execute(inner -> pendingTimeouts.timeoutOne(id))))
          .isTrue();
      assertThat(pendingTimeouts.timeoutOne(id)).isFalse();
      stale.setName("caller-name-after-lost-race");
      jobs.saveAndFlush(stale);
      return null;
    });
    var row = row(id);
    assertThat(row.get("status")).isEqualTo("CANCELLED");
    assertThat(row.get("failure")).isEqualTo("审批待决超时");
    assertThat(row.get("approval_state")).isEqualTo("PENDING");
    assertThat(row.get("finished_at")).isNotNull();
    assertThat(row.get("lease_token")).isNull();
    assertThat(jobs.findById(id).orElseThrow().getName())
        .isEqualTo("caller-name-after-lost-race");
    assertThat(auditCount("EXPORT_APPROVAL_PENDING_TIMEOUT")).isEqualTo(1);
  }

  /** R3 零行竞争（A6，MySQL 同构）：胜者先提交 FAILED（分支①），外层 0 行早退同上断言。 */
  @Test void mysqlA6ZeroRowRaceKeepsWinnerTerminalStateAndCallerChange() {
    long id = frozenJob(ApprovalState.APPROVED, "DATE_ADD(UTC_TIMESTAMP(6), INTERVAL 1 HOUR)");
    jdbc.update(
        "update dataset_execution_jobs set approval_rules_version='rules-old-v1' where id=?",
        id);
    TransactionTemplate winner = requiresNew();
    outer.execute(status -> {
      DatasetJob stale = jobs.findById(id).orElseThrow();
      assertThat(Boolean.TRUE.equals(winner.execute(inner -> staleCleanups.cleanupOne(id, RULES))))
          .isTrue();
      assertThat(staleCleanups.cleanupOne(id, RULES)).isFalse();
      stale.setName("caller-name-after-lost-race");
      jobs.saveAndFlush(stale);
      return null;
    });
    var row = row(id);
    assertThat(row.get("status")).isEqualTo("FAILED");
    assertThat(row.get("failure")).isEqualTo("审批规则已变化，请重新创建导出");
    assertThat(row.get("finished_at")).isNotNull();
    assertThat(row.get("lease_token")).isNull();
    assertThat(jobs.findById(id).orElseThrow().getName())
        .isEqualTo("caller-name-after-lost-race");
    assertThat(auditCount("EXPORT_APPROVAL_STALE")).isEqualTo(1);
    assertThat(auditCount("EXPORT_APPROVAL_EXPIRED")).isZero();
  }

  /**
   * H20-CLAIM-CLEANUP-SCAN-STATUS-01（R2）：真实 MySQL 扫描集合断言——非 QUEUED（历史终态
   * NOT_REQUIRED+NULL 事实 / RUNNING 归恢复分支）不占名额；三分支 QUEUED 仍扫到；成功后
   * 不再入集合。UTC 时钟由 DATE_ADD/DATE_SUB 表达，不用客户端时钟解释。
   */
  @Test void mysqlStaleScanExcludesNonQueuedAndKeepsThreeQueuedBranches() {
    long historical = frozenJob(ApprovalState.NOT_REQUIRED, null);
    jdbc.update(
        "update dataset_execution_jobs set status='FAILED', failure='历史行',"
            + " approval_fingerprint=NULL, allowed_max_rows=NULL, allowed_max_bytes=NULL"
            + " where id=?",
        historical);
    long running = frozenJob(ApprovalState.APPROVED, "DATE_SUB(UTC_TIMESTAMP(6), INTERVAL 1 MINUTE)");
    jdbc.update(
        "update dataset_execution_jobs set status='RUNNING', lease_token='lease-old',"
            + " lease_until=DATE_SUB(UTC_TIMESTAMP(6), INTERVAL 1 MINUTE) where id=?",
        running);
    long rulesChanged = frozenJob(ApprovalState.APPROVED, "DATE_ADD(UTC_TIMESTAMP(6), INTERVAL 1 HOUR)");
    jdbc.update(
        "update dataset_execution_jobs set approval_rules_version='rules-old-v1' where id=?",
        rulesChanged);
    long nullValidity = frozenJob(ApprovalState.APPROVED, null);
    long expired = frozenJob(ApprovalState.APPROVED, "DATE_SUB(UTC_TIMESTAMP(6), INTERVAL 1 MINUTE)");
    assertThat(sql.staleIds(RULES, 200, 0))
        .containsExactlyInAnyOrder(rulesChanged, nullValidity, expired)
        .doesNotContain(historical, running);
    assertThat(staleCleanups.sweep()).isEqualTo(3);
    assertThat(sql.staleIds(RULES, 200, 0)).isEmpty(); // 成功终态行离开扫描集合
  }

  // ---- 夹具：validUntilSql 为 DB 时钟 SQL 表达式或 null ----

  private long frozenJob(ApprovalState state, String validUntilSql) {
    DatasetJob job = baseRow(state);
    jobs.saveAndFlush(job);
    if (validUntilSql != null) {
      jdbc.update(
          "update dataset_execution_jobs set approval_valid_until=" + validUntilSql
              + " where id=?",
          job.getId());
    }
    return job.getId();
  }

  private long pendingJob(String pendingExpiresSql) {
    DatasetJob job = baseRow(ApprovalState.PENDING);
    jobs.saveAndFlush(job);
    jdbc.update(
        "update dataset_execution_jobs set pending_expires_at=" + pendingExpiresSql
            + " where id=?",
        job.getId());
    return job.getId();
  }

  private DatasetJob baseRow(ApprovalState state) {
    DatasetJob job = new DatasetJob();
    job.setTenantId(1L);
    job.setGameId(1L);
    job.setOwner("claim-cleanup-mysql-owner");
    job.setQuestionId(1L);
    job.setQuestionVersion(1L);
    job.setName("claim-cleanup-mysql");
    job.setRequestKey(UUID.randomUUID().toString());
    job.setSpecJson("{\"q\":1}");
    job.setPolicyStamp("stamp-v1");
    job.setStatus("QUEUED");
    job.setApprovalState(state);
    job.setApprovalFingerprint(FINGERPRINT);
    job.setApprovalRulesVersion(RULES);
    job.setAllowedMaxRows(5000L);
    job.setAllowedMaxBytes(4_000_000L);
    job.setFormat("CSV");
    return job;
  }

  private java.util.Map<String, Object> row(long id) {
    return jdbc.queryForMap(
        "select status, failure, finished_at, lease_token, lease_until, approval_state"
            + " from dataset_execution_jobs where id=?",
        id);
  }

  private long auditCount(String action) {
    return jdbc.queryForObject("select count(*) from audit_logs where action=?", Long.class, action);
  }

  private TransactionTemplate requiresNew() {
    TransactionTemplate transaction = new TransactionTemplate(transactionManager);
    transaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    return transaction;
  }
}
