package com.gmweb.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.gmweb.model.CommandDefinition;
import com.gmweb.model.OperationTask;
import com.gmweb.model.User;
import com.gmweb.repo.CommandDefinitionRepository;
import com.gmweb.repo.OperationTaskRepository;
import com.gmweb.repo.UserRepository;
import com.gmweb.security.BackgroundExecutionContext;
import com.gmweb.web.OperationConflictException;
import io.micrometer.core.instrument.MeterRegistry;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.SpyBean;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.support.TransactionTemplate;

@EnabledIfEnvironmentVariable(named = "GM_EQ_COMMAND_MYSQL", matches = ".+")
@SpringBootTest(properties = {"app.worker.scheduling.enabled=false", "app.scheduler.enabled=false"})
class CommandSettlementMysqlTest {
  private static final String KIND = "QA_COMMAND_SETTLEMENT";
  private static final String SUCCEEDED = "gmweb_command_succeeded";
  private static final String FAILED = "gmweb_command_failed";
  private static final String DISCARDED = "gmweb_command_outcome_discarded";
  private static String url;

  @Autowired CommandEngineService commands;
  @Autowired CommandWorker worker;
  @Autowired OperationTaskRepository tasks;
  @Autowired CommandDefinitionRepository definitions;
  @Autowired UserRepository users;
  @Autowired PasswordEncoder passwords;
  @Autowired TransactionTemplate tx;
  @Autowired JdbcTemplate jdbc;
  @Autowired MeterRegistry meters;
  @SpyBean OperationExecutorRegistry executors;
  private final OperationExecutor endpoint = mock(OperationExecutor.class);
  private String commandKey;
  private String submitter;
  private String reviewer;

  @DynamicPropertySource
  static void database(DynamicPropertyRegistry properties) throws Exception {
    var descriptor = new ObjectMapper().readTree(Files.readString(Path.of(System.getenv("GM_EQ_COMMAND_MYSQL"))));
    String password = Files.readString(Path.of(descriptor.path("passwordFile").asText())).trim();
    url = descriptor.path("url").asText();
    properties.add("spring.datasource.url", () -> url);
    properties.add("spring.datasource.username", () -> descriptor.path("username").asText());
    properties.add("spring.datasource.password", () -> password);
  }

  @BeforeEach void setup() {
    String suffix = UUID.randomUUID().toString();
    commandKey = "fixture.settlement." + suffix;
    submitter = createAdmin("sender-" + suffix);
    reviewer = createAdmin("reviewer-" + suffix);
    var definition = new CommandDefinition();
    definition.setTenantId(1L);
    definition.setCommandKey(commandKey);
    definition.setName("Command settlement fixture");
    definition.setInputSchemaJson("{\"type\":\"object\"}");
    definition.setExecutorKind(KIND);
    definition.setApprovalRequired(true);
    definition.setStatus("PUBLISHED");
    definitions.saveAndFlush(definition);
    doReturn(endpoint).when(executors).require(KIND);
  }

  @Test void pendingWithdrawalWinsAgainstOverlappingApproval() throws Exception {
    long id = task(OperationTask.PENDING_APPROVAL);
    var staged = new CountDownLatch(1);
    var release = new CountDownLatch(1);
    var pool = Executors.newFixedThreadPool(2);
    try {
      Future<String> withdrawal = pool.submit(() -> tx.execute(status -> {
        var outcome = cancel(id);
        staged.countDown();
        await(release);
        return outcome.getStatus();
      }));
      await(staged);
      Future<String> approval = pool.submit(() -> {
        try (var context = context(reviewer)) {
          return commands.approve(id, true, "approved", reviewer).getStatus();
        }
      });
      awaitWaiters(id, 1);
      assertThat(stored(id).getStatus()).isEqualTo(OperationTask.PENDING_APPROVAL);
      assertThat(auditActions()).isEmpty();
      release.countDown();
      assertThat(withdrawal.get(15, TimeUnit.SECONDS)).isEqualTo(OperationTask.CANCELLED);
      assertThat(approval.get(15, TimeUnit.SECONDS)).isEqualTo(OperationTask.CANCELLED);
      assertThat(claim(id, "worker", Instant.now(), 120)).isZero();
      assertThat(stored(id).getAttemptCount()).isZero();
      assertThat(auditActions()).containsExactly("COMMAND_CANCELLED");
    } finally {
      release.countDown();
      pool.shutdownNow();
    }
  }

  @Test void committedClaimWinsAgainstWaitingWithdrawalAndSecondWorker() throws Exception {
    long id = approved();
    when(endpoint.execute(any(), any(), any())).thenReturn(new OperationExecutor.ExecutionResult(1, 0, "applied"));
    var staged = new CountDownLatch(1);
    var release = new CountDownLatch(1);
    var pool = Executors.newFixedThreadPool(3);
    try {
      Future<Integer> first = pool.submit(() -> tx.execute(status -> {
        int claimed = claim(id, "first", Instant.now(), 120);
        staged.countDown();
        await(release);
        return claimed;
      }));
      await(staged);
      Future<Integer> second = pool.submit(() -> claim(id, "second", Instant.now(), 120));
      Future<OperationTask> withdrawal = pool.submit(() -> cancel(id));
      awaitWaiters(id, 2);
      assertThat(stored(id).getStatus()).isEqualTo(OperationTask.QUEUED);
      release.countDown();
      assertThat(first.get(15, TimeUnit.SECONDS)).isEqualTo(1);
      assertThat(second.get(15, TimeUnit.SECONDS)).isZero();
      assertThatThrownBy(() -> withdrawal.get(15, TimeUnit.SECONDS)).hasCauseInstanceOf(OperationConflictException.class);
      assertThat(execute(id, "second").getStatus()).isEqualTo(OperationTask.RUNNING);
      assertThat(execute(id, "first").getStatus()).isEqualTo(OperationTask.SUCCEEDED);
      assertThat(stored(id).getAttemptCount()).isEqualTo(1);
      verify(endpoint).execute(any(), any(), any());
      assertThat(auditActions()).containsExactly("COMMAND_APPROVED", "COMMAND_EXECUTED");
    } finally {
      release.countDown();
      pool.shutdownNow();
    }
  }

  @Test void successfulRetryClearsThePreviousFailureClass() {
    long id = approved();
    when(endpoint.execute(any(), any(), any())).thenThrow(new RemoteRetryableException("try again"))
        .thenReturn(new OperationExecutor.ExecutionResult(1, 0, "applied"));
    assertThat(claim(id, "first", Instant.now(), 120)).isEqualTo(1);
    OperationTask retry = execute(id, "first");
    assertThat(retry.getStatus()).isEqualTo(OperationTask.QUEUED);
    assertThat(retry.getFailureClass()).isEqualTo("RETRYABLE");
    // The claim compares against the value stored in MySQL's second-precision column.
    Instant retryAt = stored(id).getNextAttemptAt();
    assertThat(retryAt).isNotNull();
    assertThat(claim(id, "early", retryAt.minusSeconds(1), 120)).isZero();
    assertThat(claim(id, "second", retryAt, 120)).isEqualTo(1);
    assertThat(execute(id, "second").getStatus()).isEqualTo(OperationTask.SUCCEEDED);
    assertThat(jdbc.queryForObject("SELECT failure_class FROM operation_tasks WHERE id=?", String.class, id)).isNull();
    assertThat(stored(id).getAttemptCount()).isEqualTo(2);
    assertThat(auditActions()).containsExactly("COMMAND_APPROVED", "COMMAND_EXECUTED");
  }

  @Test void completeRejectedReceiptIsCountedAsFailure() {
    long id = approved();
    when(endpoint.execute(any(), any(), any())).thenReturn(new OperationExecutor.ExecutionResult(0, 1, "rejected"));
    double succeeded = count(SUCCEEDED), failed = count(FAILED);
    assertThat(claim(id, "worker", Instant.now(), 120)).isEqualTo(1);
    assertThat(execute(id, "worker").getStatus()).isEqualTo(OperationTask.FAILED);
    assertThat(stored(id).getFailedItems()).isEqualTo(1);
    assertThat(auditActions()).containsExactly("COMMAND_APPROVED", "COMMAND_EXECUTED");
    assertThat(count(SUCCEEDED)).isEqualTo(succeeded);
    assertThat(count(FAILED)).isEqualTo(failed + 1);
  }

  @Test void recoveredTaskDoesNotCountItsLateReceiptAsAnOutcome() throws Exception {
    long id = approved();
    var entered = new CountDownLatch(1);
    var release = new CountDownLatch(1);
    when(endpoint.execute(any(), any(), any())).thenAnswer(call -> {
      entered.countDown();
      await(release);
      return new OperationExecutor.ExecutionResult(1, 0, "late");
    });
    double succeeded = count(SUCCEEDED), failed = count(FAILED), discarded = count(DISCARDED);
    var pool = Executors.newSingleThreadExecutor();
    try {
      assertThat(claim(id, "expired", Instant.now(), 5)).isEqualTo(1);
      var running = pool.submit(() -> execute(id, "expired"));
      await(entered);
      Instant lease = stored(id).getLeaseUntil();
      while (lease.isAfter(Instant.now())) Thread.sleep(25);
      assertThat(worker.recoverExpired()).isPositive();
      assertThat(stored(id).getStatus()).isEqualTo(OperationTask.MANUAL_REVIEW);
      release.countDown();
      assertThat(running.get(15, TimeUnit.SECONDS).getStatus()).isEqualTo(OperationTask.MANUAL_REVIEW);
      assertThat(stored(id).getFailureClass()).isEqualTo("UNKNOWN");
      assertThat(stored(id).getSucceededItems()).isZero();
      assertThat(auditActions()).containsExactly("COMMAND_APPROVED", "COMMAND_RECOVERED");
      assertThat(count(SUCCEEDED)).isEqualTo(succeeded);
      assertThat(count(FAILED)).isEqualTo(failed);
      assertThat(count(DISCARDED)).isEqualTo(discarded + 1);
    } finally {
      release.countDown();
      pool.shutdownNow();
    }
  }

  private long approved() {
    long id = task(OperationTask.PENDING_APPROVAL);
    try (var context = context(reviewer)) {
      assertThat(commands.approve(id, true, "verified", reviewer).getStatus()).isEqualTo(OperationTask.QUEUED);
    }
    return id;
  }

  private long task(String status) {
    var task = new OperationTask();
    task.setCommandKey(commandKey);
    task.setOperationKind(commandKey);
    task.setExecutorKind(KIND);
    task.setStatus(status);
    task.setOperatorName(submitter);
    task.setRequestPayload("{}");
    task.setTotalItems(1);
    return tasks.saveAndFlush(task).getId();
  }

  private String createAdmin(String name) {
    var user = new User();
    user.setUsername(name);
    user.setRole("ADMIN");
    user.setTenantId(1L);
    user.setPassword(passwords.encode(UUID.randomUUID().toString()));
    return users.saveAndFlush(user).getUsername();
  }

  private static BackgroundExecutionContext context(String actor) {
    return new BackgroundExecutionContext(1L, null, null, actor);
  }

  private OperationTask cancel(long id) {
    try (var context = context(submitter)) {
      return commands.cancel(id, "withdrawn", submitter);
    }
  }

  private OperationTask execute(long id, String workerId) {
    try (var context = context(submitter)) {
      return commands.execute(id, workerId);
    }
  }

  private OperationTask stored(long id) {
    return tasks.findById(id).orElseThrow();
  }

  private int claim(long id, String workerId, Instant now, long seconds) {
    return tasks.claim(id, workerId, now.plusSeconds(seconds), now);
  }

  private List<String> auditActions() {
    return jdbc.queryForList("SELECT action FROM audit_logs WHERE tenant_id=1 AND target=? ORDER BY id", String.class, commandKey);
  }

  private double count(String metric) {
    var counter = meters.find(metric).counter();
    return counter == null ? 0 : counter.count();
  }

  private static void await(CountDownLatch latch) {
    try {
      assertThat(latch.await(15, TimeUnit.SECONDS)).isTrue();
    } catch (InterruptedException stopped) {
      Thread.currentThread().interrupt();
      throw new AssertionError(stopped);
    }
  }

  private static void awaitWaiters(long id, int count) throws Exception {
    try (var observer = DriverManager.getConnection(url, "root", System.getenv("SPRING_FLYWAY_PASSWORD"));
        var statement = observer.prepareStatement("""
            SELECT COUNT(DISTINCT w.REQUESTING_ENGINE_TRANSACTION_ID)
            FROM performance_schema.data_lock_waits w
            JOIN performance_schema.data_locks l ON w.REQUESTING_ENGINE_LOCK_ID=l.ENGINE_LOCK_ID
            WHERE l.OBJECT_SCHEMA=DATABASE() AND l.OBJECT_NAME='operation_tasks'
              AND l.INDEX_NAME='PRIMARY' AND l.LOCK_DATA=?
            """)) {
      statement.setString(1, Long.toString(id));
      long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(12);
      do {
        try (var rows = statement.executeQuery()) {
          if (rows.next() && rows.getInt(1) == count) {
            System.out.println("Observed " + count + " MySQL waiter(s) on the command primary-key row");
            return;
          }
        }
        Thread.sleep(25);
      } while (System.nanoTime() < deadline);
      throw new AssertionError("Expected " + count + " MySQL waiters on the command row");
    }
  }
}
