package com.gmweb.queryexecution;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.reset;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.gmweb.queryexecution.ExportApprovalDecisionCommand.Verdict;
import com.gmweb.queryexecution.ExportApprovalDecisionResult.Outcome;
import com.gmweb.queryexecution.approval.ApprovalState;
import com.gmweb.testsupport.MysqlApprovalUserFixture;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import javax.sql.DataSource;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 实际 MySQL 上的裁决关键正反例（R5 §5.3/§5.5/§10.3）一次：双 CAS、REPEATABLE READ 下
 * FOR UPDATE 当前读分类、DB UTC 时钟截止边界、审计失败整体回滚。使用唯一临时 schema，
 * 测试后删除；不接生产受理、worker 禁用。不以此宣称 MySQL 事务全量正确（H2 组件定向
 * 覆盖其余正反例）。
 */
@SpringBootTest(properties = "app.worker.scheduling.enabled=false")
@EnabledIfEnvironmentVariable(named = "GM_PLATFORM_MYSQL", matches = ".+")
class ExportApprovalDecisionMysqlTest extends AbstractExportApprovalDecisionTest {

  private static final String APPROVER_A = "approver-a";
  private static final String APPROVER_B = "approver-b";
  private static String adminUrl;
  private static String adminUser;
  private static String adminPassword;
  private static String schema;
  private static boolean fixtureGranted;

  @Autowired PlatformTransactionManager transactionManager;

  @DynamicPropertySource
  static void database(DynamicPropertyRegistry properties) throws Exception {
    var descriptor =
        new ObjectMapper().readTree(Files.readString(Path.of(System.getenv("GM_PLATFORM_MYSQL"))));
    adminUrl = descriptor.path("url").asText();
    adminUser = descriptor.path("username").asText();
    adminPassword = Files.readString(Path.of(descriptor.path("passwordFile").asText())).trim();
    schema = "h20_dc_d01_" + Long.toUnsignedString(System.nanoTime(), 36);
    try (var connection = DriverManager.getConnection(adminUrl, adminUser, adminPassword);
        var statement = connection.createStatement()) {
      statement.executeUpdate("CREATE SCHEMA `" + schema + "` CHARACTER SET utf8mb4");
    }
    String url =
        adminUrl.replaceFirst("^(jdbc:mysql://[^/]+)/[^?]*(\\?.*)?$", "$1/" + schema + "$2");
    properties.add("spring.datasource.url", () -> url);
    properties.add("spring.datasource.username", () -> adminUser);
    properties.add("spring.datasource.password", () -> adminPassword);
    properties.add("spring.datasource.hikari.connection-init-sql", () -> "SET SESSION time_zone='+00:00'");
    properties.add("app.platform.query.approval-approved-ttl-seconds", () -> "3600");
    properties.add("app.data-platform.worker.enabled", () -> "false");
  }

  @BeforeAll
  static void grantUserTriggers(@Autowired DataSource dataSource) throws Exception {
    MysqlApprovalUserFixture.grant(dataSource, schema);
    fixtureGranted = true;
  }

  @AfterAll
  static void dropSchema() throws Exception {
    if (schema == null) return;
    try (var connection = DriverManager.getConnection(adminUrl, adminUser, adminPassword)) {
      MysqlApprovalUserFixture.dropSchema(connection, schema, fixtureGranted);
    }
  }

  private void registerApprovers() {
    registerUser(APPROVER_A, "ADMIN", 1L);
    registerUser(APPROVER_B, "ADMIN", 1L);
    registerUser("owner", "ADMIN", 1L);
    registerUser("viewer", "VIEWER", 1L);
  }

  @Test
  void doubleCasApproveAndRejectReachDecidedStatesWithDbClockAuthority() {
    registerApprovers();
    long approveId = newPendingJob("owner", null);
    long rejectId = newPendingJob("owner", null);
    setLeaseByDbClock(rejectId);
    login(APPROVER_A, 1L);
    ExportApprovalDecisionResult approved =
        service.decide(new ExportApprovalDecisionCommand(approveId, Verdict.APPROVE, FINGERPRINT));
    assertThat(approved.outcome()).isEqualTo(Outcome.APPROVED);
    assertThat(Duration.between(approved.approvedAt(), approved.approvalValidUntil()))
        .isCloseTo(Duration.ofSeconds(TTL_SECONDS), Duration.ofSeconds(2));
    ExportApprovalDecisionResult rejected =
        service.decide(new ExportApprovalDecisionCommand(rejectId, Verdict.REJECT, FINGERPRINT));
    assertThat(rejected.outcome()).isEqualTo(Outcome.REJECTED);
    DatasetJob approveRow = row(approveId);
    assertThat(approveRow.getApprovalState()).isEqualTo(ApprovalState.APPROVED);
    assertThat(approveRow.getApprovedAt()).isNotNull();
    assertThat(approveRow.getPendingExpiresAt()).isNull();
    assertFrozenFactsUnchanged(approveRow);
    DatasetJob rejectRow = row(rejectId);
    assertThat(rejectRow.getStatus()).isEqualTo("FAILED");
    assertThat(rejectRow.getFailure()).isEqualTo("审批已拒绝");
    assertThat(rejectRow.getFinishedAt()).isNotNull();
    assertThat(rejectRow.getLeaseToken()).isNull();
    assertThat(rejectRow.getLeaseUntil()).isNull();
    assertThat(rejectRow.getPendingExpiresAt()).isNull();
    assertThat(rejectRow.getApprovalValidUntil()).isNull();
    assertThat(auditCount("EXPORT_APPROVAL_APPROVED", approveId)).isEqualTo(1);
    assertThat(auditCount("EXPORT_APPROVAL_REJECTED", rejectId)).isEqualTo(1);
  }

  @Test
  void pendingDeadlineBoundaryUsesDatabaseUtcClock() {
    registerApprovers();
    long equalId = newPendingJob("owner", null);
    long pastId = newPendingJob("owner", null);
    long futureId = newPendingJob("owner", null);
    login(APPROVER_A, 1L);
    new TransactionTemplate(transactionManager).executeWithoutResult(status -> {
      // The column has second precision. Pin the clock on the same connection as all three CAS calls.
      jdbc.execute("SET SESSION timestamp=UNIX_TIMESTAMP()");
      try {
        setPendingDeadlineByDbClock(equalId, 0);
        setPendingDeadlineByDbClock(pastId, -60);
        setPendingDeadlineByDbClock(futureId, 60);
        assertThat(jdbc.queryForObject("SELECT pending_expires_at=UTC_TIMESTAMP(6)"
            + " FROM dataset_execution_jobs WHERE id=?", Boolean.class, equalId)).isTrue();
        assertThat(service.decide(new ExportApprovalDecisionCommand(equalId, Verdict.APPROVE, FINGERPRINT)).outcome())
            .isEqualTo(Outcome.PENDING_EXPIRED);
        assertThat(service.decide(new ExportApprovalDecisionCommand(pastId, Verdict.APPROVE, FINGERPRINT)).outcome())
            .isEqualTo(Outcome.PENDING_EXPIRED);
        assertThat(service.decide(new ExportApprovalDecisionCommand(futureId, Verdict.APPROVE, FINGERPRINT)).outcome())
            .isEqualTo(Outcome.APPROVED);
      } finally {
        jdbc.execute("SET SESSION timestamp=DEFAULT");
      }
    });
    assertThat(row(equalId).getApprovalState()).isEqualTo(ApprovalState.PENDING);
    assertThat(row(pastId).getApprovalState()).isEqualTo(ApprovalState.PENDING);
    assertThat(decisionAuditTotal()).isEqualTo(1);
  }

  /** 确定性 RR 交错的一轮证据（H20-DECISION-CORE-MYSQL-RR-INTERLEAVING-01）。 */
  private record InterleaveEvidence(
      ExportApprovalDecisionResult winnerResult,
      ExportApprovalDecisionResult loserResult,
      String loserSnapshotApproval,
      String loserStaleApproval,
      String isolation,
      long loserCasElapsedMs,
      boolean lockWaitObserved) {}

  private static void awaitLatch(CountDownLatch latch) {
    try {
      if (!latch.await(60, TimeUnit.SECONDS))
        throw new IllegalStateException("确定性交错 latch 等待超时");
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException(e);
    }
  }

  /** 从独立连接核对指定输家、胜者和审批任务行形成的锁等待。 */
  private boolean waitForLockWaitObserved(long loser, long winner, long jobId) throws Exception {
    assertThat(loser).isPositive().isNotEqualTo(winner);
    assertThat(winner).isPositive();
    try (var connection = jdbc.getDataSource().getConnection();
        var statement = connection.prepareStatement("""
            SELECT EXISTS (
              SELECT 1 FROM performance_schema.data_lock_waits w
              JOIN performance_schema.threads requester ON requester.THREAD_ID=w.REQUESTING_THREAD_ID
              JOIN performance_schema.threads blocker ON blocker.THREAD_ID=w.BLOCKING_THREAD_ID
              JOIN performance_schema.data_locks target_lock ON target_lock.ENGINE_LOCK_ID=w.REQUESTING_ENGINE_LOCK_ID
              WHERE requester.PROCESSLIST_ID=? AND blocker.PROCESSLIST_ID=?
                AND target_lock.OBJECT_SCHEMA=? AND target_lock.OBJECT_NAME='dataset_execution_jobs'
                AND target_lock.LOCK_TYPE='RECORD' AND target_lock.INDEX_NAME='PRIMARY' AND target_lock.LOCK_DATA=?
            )
            """)) {
      statement.setQueryTimeout(5);
      statement.setLong(1, loser);
      statement.setLong(2, winner);
      statement.setString(3, schema);
      statement.setString(4, Long.toString(jobId));
      for (int i = 0; i < 20; i++) {
        boolean waiting = hasTargetLockWait(statement);
        Thread.sleep(300);
        if (waiting) return hasTargetLockWait(statement);
      }
      return false;
    }
  }

  private static boolean hasTargetLockWait(PreparedStatement statement) throws SQLException {
    try (var result = statement.executeQuery()) {
      return result.next() && result.getBoolean(1);
    }
  }

  /**
   * 确定性 RR 交错（修复 H20-DECISION-CORE-MYSQL-RR-INTERLEAVING-01，替代旧 barrier 起跑）：
   * 1) 输家事务先普通读 QUEUED+PENDING 建立 REPEATABLE READ 旧快照；
   * 2) 胜者事务执行 CAS 后、提交前暂停并持有行锁；
   * 3) 输家发起 CAS，并经 performance_schema 两次确认输家正在等待该胜者持有的任务行锁；
   * 4) 胜者提交后输家 CAS 0 行，经 FOR UPDATE 当前读分类已提交胜者。
   */
  private InterleaveEvidence deterministicRrInterleave(long jobId, Verdict loserVerdict)
      throws Exception {
    CountDownLatch loserSnapshotReady = new CountDownLatch(1);
    CountDownLatch releaseLoserCas = new CountDownLatch(1);
    CountDownLatch loserCasStarted = new CountDownLatch(1);
    CountDownLatch winnerCasDone = new CountDownLatch(1);
    CountDownLatch releaseWinnerCommit = new CountDownLatch(1);
    TransactionTemplate template = new TransactionTemplate(transactionManager);
    ExecutorService pool = Executors.newFixedThreadPool(2);
    AtomicReference<ExportApprovalDecisionResult> loserRef = new AtomicReference<>();
    AtomicReference<String> isolationRef = new AtomicReference<>();
    AtomicReference<String> snapshotRef = new AtomicReference<>();
    AtomicReference<String> staleRef = new AtomicReference<>();
    AtomicReference<Long> elapsedRef = new AtomicReference<>();
    AtomicReference<Boolean> lockWaitRef = new AtomicReference<>(Boolean.FALSE);
    AtomicLong loserConnection = new AtomicLong();
    AtomicLong winnerConnection = new AtomicLong();
    try {
      Future<?> loserFuture =
          pool.submit(
              () ->
                  template.executeWithoutResult(
                      status -> {
                        login(APPROVER_B, 1L);
                        loserConnection.set(jdbc.queryForObject("SELECT CONNECTION_ID()", Long.class));
                        isolationRef.set(
                            jdbc.queryForObject("SELECT @@transaction_isolation", String.class));
                        snapshotRef.set(
                            jdbc.queryForObject(
                                "SELECT approval_state FROM dataset_execution_jobs WHERE id=?",
                                String.class,
                                jobId));
                        loserSnapshotReady.countDown();
                        awaitLatch(releaseLoserCas);
                        loserCasStarted.countDown();
                        long start = System.nanoTime();
                        loserRef.set(
                            service.decide(
                                new ExportApprovalDecisionCommand(jobId, loserVerdict, FINGERPRINT)));
                        elapsedRef.set((System.nanoTime() - start) / 1_000_000L);
                        // RR 普通读仍停留旧快照；classify 的 FOR UPDATE 当前读已见已提交胜者
                        staleRef.set(
                            jdbc.queryForObject(
                                "SELECT approval_state FROM dataset_execution_jobs WHERE id=?",
                                String.class,
                                jobId));
                      }));
      assertThat(loserSnapshotReady.await(60, TimeUnit.SECONDS)).isTrue();
      Future<ExportApprovalDecisionResult> winnerFuture =
          pool.submit(
              () ->
                  template.execute(
                      status -> {
                        login(APPROVER_A, 1L);
                        winnerConnection.set(jdbc.queryForObject("SELECT CONNECTION_ID()", Long.class));
                        ExportApprovalDecisionResult result =
                            service.decide(
                                new ExportApprovalDecisionCommand(
                                    jobId, Verdict.APPROVE, FINGERPRINT));
                        winnerCasDone.countDown();
                        awaitLatch(releaseWinnerCommit);
                        return result;
                      }));
      assertThat(winnerCasDone.await(60, TimeUnit.SECONDS)).isTrue();
      releaseLoserCas.countDown();
      assertThat(loserCasStarted.await(60, TimeUnit.SECONDS)).isTrue();
      lockWaitRef.set(waitForLockWaitObserved(loserConnection.get(), winnerConnection.get(), jobId));
      releaseWinnerCommit.countDown();
      ExportApprovalDecisionResult winner = winnerFuture.get(60, TimeUnit.SECONDS);
      loserFuture.get(60, TimeUnit.SECONDS);
      return new InterleaveEvidence(
          winner,
          loserRef.get(),
          snapshotRef.get(),
          staleRef.get(),
          isolationRef.get(),
          elapsedRef.get(),
          lockWaitRef.get());
    } finally {
      releaseLoserCas.countDown();
      releaseWinnerCommit.countDown();
      pool.shutdownNow();
    }
  }

  @Test
  void repeatableReadSameDirectionLoserWaitsRowLockAndClassifiesCommittedWinner() throws Exception {
    registerApprovers();
    long id = newPendingJob("owner", null);
    InterleaveEvidence evidence = deterministicRrInterleave(id, Verdict.APPROVE);
    assertThat(evidence.isolation()).isEqualToIgnoringCase("REPEATABLE-READ");
    assertThat(evidence.loserSnapshotApproval()).as("输家旧快照建立于胜者提交前").isEqualTo("PENDING");
    assertThat(evidence.lockWaitObserved()).as("输家 CAS 必须真实等待胜者行锁").isTrue();
    assertThat(evidence.loserCasElapsedMs()).as("锁等待耗时不少于一个确认轮询周期").isGreaterThan(250L);
    assertThat(evidence.winnerResult().outcome()).isEqualTo(Outcome.APPROVED);
    assertThat(evidence.loserResult().outcome()).isEqualTo(Outcome.ALREADY_DECIDED);
    assertThat(evidence.loserResult().approvedBy()).isEqualTo(APPROVER_A);
    assertThat(evidence.loserStaleApproval())
        .as("RR 快照确实过期：普通读仍 PENDING，而 FOR UPDATE 当前读分类到已提交胜者")
        .isEqualTo("PENDING");
    DatasetJob finalRow = row(id);
    assertThat(finalRow.getApprovalState()).isEqualTo(ApprovalState.APPROVED);
    assertThat(finalRow.getApprovedBy()).isEqualTo(APPROVER_A);
    assertThat(finalRow.getStatus()).isEqualTo("QUEUED");
    assertThat(auditCount("EXPORT_APPROVAL_APPROVED", id)).isEqualTo(1);
    assertThat(auditCount("EXPORT_APPROVAL_REJECTED", id)).isZero();
  }

  @Test
  void repeatableReadOppositeDirectionLoserWaitsRowLockAndClassifiesCommittedWinner()
      throws Exception {
    registerApprovers();
    long id = newPendingJob("owner", null);
    InterleaveEvidence evidence = deterministicRrInterleave(id, Verdict.REJECT);
    assertThat(evidence.isolation()).isEqualToIgnoringCase("REPEATABLE-READ");
    assertThat(evidence.loserSnapshotApproval()).isEqualTo("PENDING");
    assertThat(evidence.lockWaitObserved()).as("输家 CAS 必须真实等待胜者行锁").isTrue();
    assertThat(evidence.loserCasElapsedMs()).isGreaterThan(250L);
    assertThat(evidence.winnerResult().outcome()).isEqualTo(Outcome.APPROVED);
    assertThat(evidence.loserResult().outcome()).isEqualTo(Outcome.OPPOSITE_DECISION);
    assertThat(evidence.loserResult().approvedBy()).isEqualTo(APPROVER_A);
    assertThat(evidence.loserStaleApproval()).isEqualTo("PENDING");
    DatasetJob finalRow = row(id);
    assertThat(finalRow.getApprovalState()).isEqualTo(ApprovalState.APPROVED);
    assertThat(finalRow.getStatus()).isEqualTo("QUEUED");
    assertThat(auditCount("EXPORT_APPROVAL_APPROVED", id)).isEqualTo(1);
    assertThat(auditCount("EXPORT_APPROVAL_REJECTED", id)).isZero();
  }

  /**
   * H20-DECISION-CORE-JPA-STALE-01 正式回归（D03，源自 V02 归档探针）：输家 RR 事务先普通读
   * 审批状态/name 建立旧快照 → 胜者在另一事务更新 name 并成功批准提交 → 输家同向重试，
   * CAS 零行、FOR UPDATE 当前读分类 ALREADY_DECIDED → 输家提交。断言裁决事实保留（首次
   * 审批人为胜者、APPROVED、恰一条批准审计）且胜者更新的无关字段 name 不被旧 RR 快照
   * 经持久化上下文同步写回。
   */
  @Test
  void rrStaleSnapshotNoOpRetryMustNotOverwriteWinnersUnrelatedField() throws Exception {
    registerApprovers();
    long id = newPendingJob("owner", null);
    CountDownLatch snapshotReady = new CountDownLatch(1);
    CountDownLatch retryAllowed = new CountDownLatch(1);
    AtomicReference<String> oldState = new AtomicReference<>();
    AtomicReference<String> oldName = new AtomicReference<>();
    var pool = Executors.newSingleThreadExecutor();
    try {
      var loser =
          pool.submit(
              () ->
                  new TransactionTemplate(transactionManager)
                      .execute(
                          tx -> {
                            login(APPROVER_B, 1L);
                            oldState.set(
                                jdbc.queryForObject(
                                    "SELECT approval_state FROM dataset_execution_jobs WHERE id=?",
                                    String.class,
                                    id));
                            oldName.set(
                                jdbc.queryForObject(
                                    "SELECT name FROM dataset_execution_jobs WHERE id=?",
                                    String.class,
                                    id));
                            snapshotReady.countDown();
                            awaitStaleLatch(retryAllowed);
                            return service.decide(
                                new ExportApprovalDecisionCommand(id, Verdict.APPROVE, FINGERPRINT));
                          }));
      assertThat(snapshotReady.await(60, TimeUnit.SECONDS)).isTrue();
      login(APPROVER_A, 1L);
      new TransactionTemplate(transactionManager)
          .executeWithoutResult(
              tx -> {
                jdbc.update(
                    "UPDATE dataset_execution_jobs SET name=? WHERE id=?", "winner-new-name", id);
                assertThat(
                        service.decide(
                                new ExportApprovalDecisionCommand(id, Verdict.APPROVE, FINGERPRINT))
                            .outcome())
                    .isEqualTo(Outcome.APPROVED);
              });
      assertThat(
              jdbc.queryForObject(
                  "SELECT name FROM dataset_execution_jobs WHERE id=?", String.class, id))
          .as("胜者提交后，开始同向重试前的行内无关字段")
          .isEqualTo("winner-new-name");
      retryAllowed.countDown();
      assertThat(loser.get(60, TimeUnit.SECONDS).outcome()).isEqualTo(Outcome.ALREADY_DECIDED);
      assertThat(loser.get(60, TimeUnit.SECONDS).approvedBy())
          .as("首次审批人保持为胜者，不被同向重试改写")
          .isEqualTo(APPROVER_A);
      assertThat(oldState.get()).as("输家旧快照建立于胜者提交前").isEqualTo("PENDING");
      assertThat(oldName.get()).isEqualTo("decision-core");
      assertThat(
              jdbc.queryForObject(
                  "SELECT approval_state FROM dataset_execution_jobs WHERE id=?", String.class, id))
          .isEqualTo("APPROVED");
      assertThat(
              jdbc.queryForObject(
                  "SELECT name FROM dataset_execution_jobs WHERE id=?", String.class, id))
          .as("CAS 零行同向重试不得把胜者更新的非审批字段写回旧快照")
          .isEqualTo("winner-new-name");
      assertThat(auditCount("EXPORT_APPROVAL_APPROVED", id)).isEqualTo(1);
      assertThat(auditCount("EXPORT_APPROVAL_REJECTED", id)).isZero();
    } finally {
      retryAllowed.countDown();
      pool.shutdownNow();
    }
  }

  private static void awaitStaleLatch(CountDownLatch latch) {
    try {
      if (!latch.await(60, TimeUnit.SECONDS))
        throw new IllegalStateException("旧快照重试 latch 等待超时");
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException(e);
    }
  }

  @Test
  void auditFailureRollsBackCasOnRealMysqlAndRetrySucceeds() {
    registerApprovers();
    long id = newPendingJob("owner", null);
    doThrow(new RuntimeException("audit-down"))
        .when(audit).record(eq(APPROVER_A), eq("EXPORT_APPROVAL_APPROVED"), anyString(), anyString());
    login(APPROVER_A, 1L);
    assertThatThrownBy(() -> service.decide(new ExportApprovalDecisionCommand(id, Verdict.APPROVE, FINGERPRINT)))
        .isInstanceOf(RuntimeException.class)
        .hasMessageContaining("audit-down");
    DatasetJob rolled = row(id);
    assertThat(rolled.getApprovalState()).isEqualTo(ApprovalState.PENDING);
    assertThat(rolled.getApprovedBy()).isNull();
    assertThat(decisionAuditTotal()).isZero();
    reset(audit);
    assertThat(service.decide(new ExportApprovalDecisionCommand(id, Verdict.APPROVE, FINGERPRINT)).outcome())
        .isEqualTo(Outcome.APPROVED);
    assertThat(auditCount("EXPORT_APPROVAL_APPROVED", id)).isEqualTo(1);
  }

  @Test
  void boundaryNegativesOnRealMysql() {
    registerApprovers();
    long badFpId = newPendingJob("owner", null);
    long selfId = newPendingJob("owner", null);
    long crossTenantId = newPendingJob("owner", null);
    long wrongFpId = newPendingJob("owner", null);
    long noPermId = newPendingJob("owner", null);
    login(APPROVER_A, 1L);
    assertThatThrownBy(() -> service.decide(new ExportApprovalDecisionCommand(badFpId, Verdict.APPROVE, "zz")))
        .isInstanceOf(IllegalArgumentException.class);
    login("owner", 1L);
    assertThat(service.decide(new ExportApprovalDecisionCommand(selfId, Verdict.APPROVE, FINGERPRINT)).outcome())
        .isEqualTo(Outcome.SELF_APPROVAL_FORBIDDEN);
    long tenant2 = secondTenant();
    registerUser("approver-t2", "ADMIN", tenant2);
    login("approver-t2", tenant2);
    assertThat(service.decide(new ExportApprovalDecisionCommand(crossTenantId, Verdict.APPROVE, FINGERPRINT)).outcome())
        .isEqualTo(Outcome.NOT_FOUND);
    login(APPROVER_A, 1L);
    service.decide(new ExportApprovalDecisionCommand(wrongFpId, Verdict.APPROVE, FINGERPRINT));
    login(APPROVER_B, 1L);
    assertThat(service.decide(new ExportApprovalDecisionCommand(wrongFpId, Verdict.APPROVE, OTHER_FINGERPRINT)).outcome())
        .isEqualTo(Outcome.FINGERPRINT_MISMATCH);
    login("viewer", 1L);
    assertThatThrownBy(() -> service.decide(new ExportApprovalDecisionCommand(noPermId, Verdict.APPROVE, FINGERPRINT)))
        .isInstanceOf(AccessDeniedException.class);
    for (long id : new long[] {badFpId, selfId, crossTenantId, wrongFpId, noPermId}) {
      if (id == wrongFpId) continue;
      assertThat(row(id).getApprovalState()).isEqualTo(ApprovalState.PENDING);
    }
    assertThat(auditCount("EXPORT_APPROVAL_APPROVED", wrongFpId)).isEqualTo(1);
    assertThat(decisionAuditTotal()).isEqualTo(1);
  }
}
