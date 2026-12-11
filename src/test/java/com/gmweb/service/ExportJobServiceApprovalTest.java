package com.gmweb.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.reset;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.gmweb.model.ExportJob;
import com.gmweb.repo.ExportJobApprovalStore;
import com.gmweb.repo.ExportJobRepository;
import com.gmweb.security.TenantContext;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.SpyBean;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.transaction.PlatformTransactionManager;

/** H2 transaction and classification evidence for LR-01; no LR-02 expiry behavior is produced. */
@SpringBootTest(
    properties = {
      "spring.datasource.url=jdbc:h2:mem:legacy-approval-cas;MODE=MySQL;DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=10000",
      "spring.datasource.username=sa",
      "spring.datasource.password=",
      "spring.jpa.hibernate.ddl-auto=none",
      "app.data-platform.worker.enabled=false",
      "app.scheduler.enabled=false"
    })
class ExportJobServiceApprovalTest {
  @Autowired ExportJobService service;
  @Autowired JdbcTemplate jdbc;
  @Autowired ObjectMapper json;
  @Autowired ExportJobRepository jobs;
  @Autowired PlatformTransactionManager transactionManager;
  @SpyBean ExportJobApprovalStore approvals;
  @SpyBean AuditService audit;

  @BeforeEach
  void clean() {
    TenantContext.set(1L);
    reset(approvals, audit);
    jdbc.update("DELETE FROM export_jobs");
    jdbc.update("DELETE FROM audit_logs");
  }

  @AfterEach
  void clearContext() {
    reset(approvals, audit);
    TenantContext.clear();
  }

  @ParameterizedTest(name = "winner approve={0}")
  @MethodSource("oppositeDirections")
  void oppositeDecisionsHaveOneWinnerAndOneAudit(boolean winnerApprove) throws Exception {
    long id = pending("owner");
    OpposingDecisionRace race = new OpposingDecisionRace();
    doAnswer(
            invocation -> {
              String actor = invocation.getArgument(2);
              int rows = race.beforeDecide(actor, invocation);
              race.afterDecide(actor, rows);
              return rows;
            })
        .when(approvals)
        .decide(eq(1L), anyLong(), anyString(), org.mockito.ArgumentMatchers.anyBoolean());
    ExecutorService pool = Executors.newFixedThreadPool(2);
    List<FutureTask<ExportJob>> futures = new ArrayList<>();
    try {
      futures.add(submit(pool, () -> approveInTransaction(id, winnerApprove, "winner")));
      await(race.winnerBeforeSql);
      // Entry into the repository is not a CAS hit or proof of owning the row lock.
      assertThat(race.winnerReady.getCount()).isEqualTo(1);
      assertThat(race.loserStarted.getCount()).isEqualTo(1);
      race.allowWinnerSql.countDown();
      await(race.winnerReady);
      futures.add(submit(pool, () -> approveInTransaction(id, !winnerApprove, "loser")));
      await(race.loserStarted);
      race.releaseWinnerCommit.countDown();
      assertDecisionOutcomes(futures);
      assertThat(race.casRows.get("winner").get()).isEqualTo(1);
      assertThat(race.casRows.get("loser").get()).isZero();
      assertThat(auditCount(id)).isEqualTo(1);
      assertThat(state(id, "status")).isEqualTo(winnerApprove ? "PENDING" : "REJECTED");
      assertThat(state(id, "approval_state")).isEqualTo(winnerApprove ? "APPROVED" : "REJECTED");
      assertThat(state(id, "approved_by")).isEqualTo("winner");
      assertThat(instant(id, "approval_decided_at")).isNotNull();
    } finally {
      race.allowWinnerSql.countDown();
      race.releaseWinnerCommit.countDown();
      pool.shutdownNow();
      for (FutureTask<ExportJob> future : futures) future.cancel(true);
      assertThat(pool.awaitTermination(30, TimeUnit.SECONDS)).isTrue();
    }
  }

  private static <T> FutureTask<T> submit(ExecutorService pool, java.util.concurrent.Callable<T> call) {
    FutureTask<T> task = new FutureTask<>(call);
    pool.execute(task);
    return task;
  }

  private static void assertDecisionOutcomes(List<FutureTask<ExportJob>> futures) throws Exception {
    int successes = 0;
    int conflicts = 0;
    for (Future<ExportJob> future : futures) {
      try {
        future.get(30, TimeUnit.SECONDS);
        successes++;
      } catch (java.util.concurrent.ExecutionException failure) {
        assertThat(failure.getCause()).isInstanceOf(LegacyExportApprovalException.class);
        assertThat(((LegacyExportApprovalException) failure.getCause()).reason())
            .isEqualTo(LegacyExportApprovalException.Reason.CONFLICT);
        conflicts++;
      }
    }
    assertThat(successes).isEqualTo(1);
    assertThat(conflicts).isEqualTo(1);
  }

  /** Test-only ordering; every decision still runs the real repository SQL and transaction. */
  private static final class OpposingDecisionRace {
    private final CountDownLatch winnerBeforeSql = new CountDownLatch(1);
    private final CountDownLatch allowWinnerSql = new CountDownLatch(1);
    private final CountDownLatch winnerReady = new CountDownLatch(1);
    private final CountDownLatch loserStarted = new CountDownLatch(1);
    private final CountDownLatch releaseWinnerCommit = new CountDownLatch(1);
    private final Map<String, AtomicInteger> casRows = Map.of(
        "winner", new AtomicInteger(-1), "loser", new AtomicInteger(-1));

    private int beforeDecide(String actor, org.mockito.invocation.InvocationOnMock invocation)
        throws Throwable {
      if ("winner".equals(actor)) {
        winnerBeforeSql.countDown();
        await(allowWinnerSql);
      } else if ("loser".equals(actor)) {
        assertThat(winnerReady.getCount()).isZero();
        loserStarted.countDown();
      }
      return (int) invocation.callRealMethod();
    }

    private void afterDecide(String actor, int rows) {
      casRows.get(actor).set(rows);
      if ("winner".equals(actor)) {
        assertThat(rows).isEqualTo(1);
        // The real update returned one; the transaction lock remains held before commit.
        winnerReady.countDown();
        await(releaseWinnerCommit);
      }
    }
  }

  private ExportJob approveInTransaction(long id, boolean approve, String actor) {
    TenantContext.set(1L);
    try {
      return new TransactionTemplate(transactionManager)
          .execute(status -> service.approve(id, approve, actor));
    } finally {
      TenantContext.clear();
    }
  }

  static Stream<Arguments> oppositeDirections() {
    return Stream.of(Arguments.of(true), Arguments.of(false));
  }

  @ParameterizedTest(name = "approve={0}, requester={1}")
  @MethodSource("firstDecisions")
  void firstDecisionSameDirectionAndNullRequester(boolean approve, String requester) throws Exception {
    long id = pending(requester);
    String actor = "approver";
    ExportJob first = service.approve(id, approve, actor);
    Instant decidedAt = first.getApprovalDecidedAt();
    assertThat(decidedAt).isNotNull();
    assertThat(first.getApprovalDecidedAt()).isEqualTo(first.getUpdatedAt());
    assertThat(instant(id, "approval_decided_at")).isEqualTo(decidedAt);
    assertThat(json.writeValueAsString(first)).contains("approvalDecidedAt");
    ExportJob retry = service.approve(id, approve, actor);
    assertThat(retry.getStatus()).isEqualTo(first.getStatus());
    assertThat(retry.getApprovalState()).isEqualTo(first.getApprovalState());
    assertThat(retry.getApprovalDecidedAt()).isEqualTo(decidedAt);
    assertThat(retry.getUpdatedAt()).isEqualTo(first.getUpdatedAt());
    assertThat(auditCount(id)).isEqualTo(1);
    assertThat(instant(id, "created_at")).isNotNull();
    ExportJob mapped = jobs.findByTenantIdAndId(1L, id).orElseThrow();
    assertThat(mapped.getApprovalDecidedAt()).isEqualTo(decidedAt);
    assertThat(mapped.getUpdatedAt()).isEqualTo(first.getUpdatedAt());
    assertThat(decidedAt).isCloseTo(Instant.now(),
        new org.assertj.core.data.TemporalUnitWithinOffset(30, java.time.temporal.ChronoUnit.SECONDS));
    jdbc.update("UPDATE export_jobs SET token_expires_at=approval_decided_at WHERE id=?", id);
    jobs.flush();
    assertThat(jobs.findByTenantIdAndId(1L, id).orElseThrow().getTokenExpiresAt())
        .isEqualTo(decidedAt);
  }

  static Stream<Arguments> firstDecisions() {
    return Stream.of(Arguments.of(true, "owner"), Arguments.of(false, "owner"),
        Arguments.of(true, null), Arguments.of(false, null));
  }

  @Test
  void selfApprovalIsRejectedButSameDirectionAfterApprovalIsIdempotent() {
    long id = pending("owner");
    assertReason(() -> service.approve(id, true, "owner"),
        LegacyExportApprovalException.Reason.SELF_APPROVAL);
    assertThat(state(id, "status")).isEqualTo("PENDING_APPROVAL");
    assertThat(auditCount(id)).isZero();
    service.approve(id, true, "other");
    assertThat(service.approve(id, true, "owner").getStatus()).isEqualTo("PENDING");
    assertThat(auditCount(id)).isEqualTo(1);
  }

  @Test
  void crossTenantAndMissingRowsUseSameNotFoundWithoutWrite() {
    long id = pending("owner");
    TenantContext.set(2L);
    assertReason(() -> service.approve(id, true, "other"),
        LegacyExportApprovalException.Reason.NOT_FOUND);
    assertReason(() -> service.approve(id + 999, true, "other"),
        LegacyExportApprovalException.Reason.NOT_FOUND);
    TenantContext.set(1L);
    assertThat(state(id, "status")).isEqualTo("PENDING_APPROVAL");
    assertThat(auditCount(id)).isZero();
  }

  @ParameterizedTest(name = "{0}/{1}, approve={2} -> {3}")
  @MethodSource("classificationMatrix")
  void legalPairsClassifyWithoutMutation(
      String status, String state, boolean approve, String outcome) {
    long id = insert(status, state, "owner");
    Instant before = instant(id, "updated_at");
    if ("200".equals(outcome)) {
      assertThat(service.approve(id, approve, "other").getStatus()).isEqualTo(status);
    } else {
      assertReason(() -> service.approve(id, approve, "other"),
          LegacyExportApprovalException.Reason.valueOf(outcome));
    }
    assertThat(state(id, "status")).isEqualTo(status);
    assertThat(state(id, "approval_state")).isEqualTo(state);
    assertThat(instant(id, "updated_at")).isEqualTo(before);
    assertThat(auditCount(id)).isZero();
  }

  static Stream<Arguments> classificationMatrix() {
    List<Arguments> cases = new ArrayList<>();
    for (String status : List.of("PENDING", "RUNNING", "SUCCEEDED", "FAILED", "EXPIRED")) {
      cases.add(Arguments.of(status, "APPROVED", true, "200"));
      cases.add(Arguments.of(status, "APPROVED", false, "CONFLICT"));
      cases.add(Arguments.of(status, "NOT_REQUIRED", true, "200"));
      cases.add(Arguments.of(status, "NOT_REQUIRED", false, "200"));
    }
    cases.add(Arguments.of("REJECTED", "REJECTED", false, "200"));
    cases.add(Arguments.of("REJECTED", "REJECTED", true, "CONFLICT"));
    // LR-02 R1/PD-11: expired decisions are 200 no-ops in both directions.
    cases.add(Arguments.of("REJECTED", "EXPIRED", true, "200"));
    cases.add(Arguments.of("REJECTED", "EXPIRED", false, "200"));
    cases.add(Arguments.of("RUNNING", "PENDING", true, "CONFLICT"));
    cases.add(Arguments.of("PENDING", "REJECTED", true, "STATE_INCONSISTENT"));
    cases.add(Arguments.of("UNKNOWN", "APPROVED", true, "STATE_INCONSISTENT"));
    return cases.stream();
  }

  @Test
  void auditFailureRollsBackCasAndAudit() {
    long id = pending("owner");
    doThrow(new IllegalStateException("audit-insert-failure"))
        .when(audit).record(anyString(), eq("EXPORT_APPROVED"), anyString(), anyString());
    assertThatThrownBy(() -> service.approve(id, true, "other"))
        .hasMessage("audit-insert-failure");
    assertThat(state(id, "status")).isEqualTo("PENDING_APPROVAL");
    assertThat(state(id, "approval_state")).isEqualTo("PENDING");
    assertThat(state(id, "approved_by")).isNull();
    assertThat(instant(id, "approval_decided_at")).isNull();
    assertThat(auditCount(id)).isZero();
  }

  @Test
  void claimInterleavingAndStaleEntityCannotOverwriteDecision() {
    long id = pending("owner");
    assertThat(jdbc.update("UPDATE export_jobs SET status='RUNNING' WHERE id=? AND "
        + "status IN ('PENDING','FAILED')", id)).isZero();
    service.approve(id, true, "other");
    assertThat(jdbc.update("UPDATE export_jobs SET status='RUNNING' WHERE id=? AND "
        + "status IN ('PENDING','FAILED')", id)).isEqualTo(1);
    Instant before = instant(id, "updated_at");
    ExportJob repeated = service.approve(id, true, "other");
    assertThat(repeated.getStatus()).isEqualTo("RUNNING");
    assertReason(() -> service.approve(id, false, "other"),
        LegacyExportApprovalException.Reason.CONFLICT);
    assertThat(instant(id, "updated_at")).isEqualTo(before);
    assertThat(auditCount(id)).isEqualTo(1);

    long staleId = pending("owner");
    ExportJob stale = service.get(staleId);
    stale.setQueryKey("stale-overwrite");
    stale.setWatermark("stale-watermark");
    service.approve(staleId, true, "other");
    ExportJob current = service.get(staleId);
    assertThat(current.getQueryKey()).isEqualTo("legacy");
    assertThat(current.getWatermark()).isNull();
    assertThat(current.getStatus()).isEqualTo("PENDING");
    assertThat(current.getApprovalDecidedAt()).isNotNull();
  }

  private long pending(String requester) {
    return insert("PENDING_APPROVAL", "PENDING", requester);
  }

  private long insert(String status, String state, String requester) {
    jdbc.update("INSERT INTO export_jobs(tenant_id,query_key,format,status,requested_by,"
        + "approval_state,updated_at) VALUES(1,'legacy','CSV',?,?,?,CURRENT_TIMESTAMP(6))",
        status, requester, state);
    return jdbc.queryForObject("SELECT MAX(id) FROM export_jobs", Long.class);
  }

  private String state(long id, String column) {
    return jdbc.queryForObject("SELECT " + column + " FROM export_jobs WHERE id=?", String.class, id);
  }

  private Instant instant(long id, String column) {
    return jdbc.queryForObject("SELECT " + column + " FROM export_jobs WHERE id=?", (rs, row) -> {
      java.sql.Timestamp value = rs.getTimestamp(1);
      return value == null ? null : value.toInstant();
    }, id);
  }

  private int auditCount(long id) {
    return jdbc.queryForObject("SELECT COUNT(*) FROM audit_logs WHERE action IN "
        + "('EXPORT_APPROVED','EXPORT_REJECTED') AND target='legacy' AND detail=?", Integer.class,
        "exportJobId=" + id);
  }

  private void assertReason(Runnable call, LegacyExportApprovalException.Reason reason) {
    assertThatThrownBy(call::run).isInstanceOfSatisfying(LegacyExportApprovalException.class,
        failure -> assertThat(failure.reason()).isEqualTo(reason));
  }

  static void await(CountDownLatch latch) {
    try {
      if (!latch.await(30, TimeUnit.SECONDS)) throw new IllegalStateException("barrier timeout");
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException(e);
    }
  }
}
