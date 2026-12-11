package com.gmweb.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.fail;

import com.gmweb.service.QuotaCrossProcessMysqlTest.LockView;
import com.gmweb.service.QuotaCrossProcessMysqlTest.LockViewSession;
import com.gmweb.service.QuotaCrossProcessMysqlTest.LockWait;
import com.gmweb.service.QuotaCrossProcessMysqlTest.NanoClock;
import com.gmweb.service.QuotaCrossProcessMysqlTest.ObservationBudget;
import com.gmweb.service.QuotaCrossProcessMysqlTest.ObservationBudgetExhausted;
import com.gmweb.service.QuotaCrossProcessMysqlTest.ObservationEnv;
import com.gmweb.service.QuotaCrossProcessMysqlTest.ObservationHook;
import com.gmweb.service.QuotaCrossProcessMysqlTest.RowLockWitness;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.Driver;
import java.sql.DriverManager;
import java.sql.DriverPropertyInfo;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.logging.Logger;
import org.junit.jupiter.api.Test;

/**
 * 锁证据身份、观察预算与见证生命周期的单元级定向断言（QUOTA-GOVERNANCE QG-4 R5）。
 *
 * <p>身份匹配部分保留 V04 已关闭的结论：辅助见证连接与陌生连接不能被当作真实改额 waiter。
 * 预算部分使用受控时钟、受控事件与假锁视图，证明“正数预算在进程事件、查询或重查阶段耗尽后
 * 不得接受成功”，并覆盖 SQL 失败、中断、超时清理与正常命中。它们不是真实 MySQL 验收；真实
 * 跨进程验收由 {@link QuotaCrossProcessMysqlTest#setQuotaWaitsForAnInFlightReserveAcrossProcesses}
 * 与 hold 用例承担。
 */
class QuotaLockWitnessTest {

  // -------------------------------------------------- 身份匹配（QG4-MULTI-INSTANCE-01，保留）

  @Test
  void witnessConnectionIsRejectedAsTheRealWaiter() {
    // A=101 持锁；见证 W=303 与真实 waiter B=202 同时排队，且都在目标表上执行 FOR UPDATE。
    // 当前实现必须只接受 B，见证与陌生连接都被拒绝——这正是 V03 的误匹配反例。
    List<LockWait> waits =
        List.of(
            new LockWait(
                101, 303, "tenants", "RECORD", "X", "select id from tenants where id=2 for update"),
            new LockWait(
                101, 999, "tenants", "RECORD", "X", "select id from tenants where id=2 for update"));
    List<String> seen = new ArrayList<>();
    assertThat(QuotaCrossProcessMysqlTest.matchRealWaiter(waits, "tenants", 202, seen)).isNull();
    assertThat(seen).hasSize(2); // 所有观察都被记录，供失败诊断
  }

  @Test
  void realWaiterIsAcceptedOnlyWithIdentityTableAndSql() {
    List<LockWait> waits =
        List.of(
            new LockWait(
                101, 202, "tenants", "RECORD", "X", "select id from tenants where id=2 for update"));
    List<String> seen = new ArrayList<>();
    LockWait hit = QuotaCrossProcessMysqlTest.matchRealWaiter(waits, "tenants", 202, seen);
    assertThat(hit).isNotNull();
    assertThat(hit.waitingConnection()).isEqualTo(202);
    assertThat(hit.blockingConnection()).isEqualTo(101);

    // 身份对但表不对：拒绝
    assertThat(
            QuotaCrossProcessMysqlTest.matchRealWaiter(
                List.of(
                    new LockWait(
                        101,
                        202,
                        "tenant_quotas",
                        "RECORD",
                        "X",
                        "select id from tenant_quotas where id=2 for update")),
                "tenants",
                202,
                new ArrayList<>()))
        .isNull();

    // 身份对但 SQL 不是锁定读：拒绝
    assertThat(
            QuotaCrossProcessMysqlTest.matchRealWaiter(
                List.of(
                    new LockWait(
                        101, 202, "tenants", "RECORD", "X", "select id from tenants where id=2")),
                "tenants",
                202,
                new ArrayList<>()))
        .isNull();
  }

  // -------------------------------------------------- 观察预算（QG4-WITNESS-LIFECYCLE-01）

  @Test
  void positiveHitWithRemainingBudgetIsAccepted() throws Exception {
    MutableClock clock = new MutableClock();
    FakeView view = new FakeView(clock);
    view.respond(List.of(aToB(202)));

    LockWait hit =
        QuotaCrossProcessMysqlTest.awaitLockWait(
            101L,
            "tenants",
            Duration.ofSeconds(30),
            budget -> 202L,
            ObservationHook.NONE,
            env(view, clock));

    assertThat(hit.waitingConnection()).isEqualTo(202);
    assertThat(hit.blockingConnection()).isEqualTo(101);
    assertThat(view.reads).isEqualTo(1);
    assertThat(view.closed).isEqualTo(1);
  }

  @Test
  void positiveBudgetExhaustedInsideStarterCannotYieldSuccess() {
    // V04 反例的当前形态：1ms 正数预算被 starter 的 20ms 受控等待耗尽。
    // 修复后不得建立观察连接、不得查询，更不得返回 hit。
    MutableClock clock = new MutableClock();
    FakeView view = new FakeView(clock);
    view.respond(List.of(aToB(202)));

    assertThatThrownBy(
            () ->
                QuotaCrossProcessMysqlTest.awaitLockWait(
                    101L,
                    "tenants",
                    Duration.ofMillis(1),
                    budget -> {
                      clock.advanceMillis(20);
                      return 202L;
                    },
                    ObservationHook.NONE,
                    env(view, clock)))
        .isInstanceOf(ObservationBudgetExhausted.class)
        .hasMessageContaining("建立锁视图观察连接前");

    assertThat(view.opened).isZero();
    assertThat(view.reads).isZero();
  }

  @Test
  void budgetExhaustedByQueryCannotAcceptHit() {
    // 查询自身耗尽预算后即使拿到了合法 A→B 记录，也不得当作成功返回。
    MutableClock clock = new MutableClock();
    FakeView view = new FakeView(clock);
    view.advanceOnReadMillis = 40;
    view.respond(List.of(aToB(202)));

    assertThatThrownBy(
            () ->
                QuotaCrossProcessMysqlTest.awaitLockWait(
                    101L,
                    "tenants",
                    Duration.ofMillis(30),
                    budget -> 202L,
                    ObservationHook.NONE,
                    env(view, clock)))
        .isInstanceOf(ObservationBudgetExhausted.class)
        .hasMessageContaining("接受锁视图命中前（第 1 次）");

    assertThat(view.reads).isEqualTo(1);
    assertThat(view.closed).isEqualTo(1);
  }

  @Test
  void budgetExhaustedDuringBackoffStopsWithoutExtraQuery() {
    // 首次未命中 → 退避耗尽剩余预算 → 不得再发起一次“本可命中”的查询。
    MutableClock clock = new MutableClock();
    FakeView view = new FakeView(clock);
    view.respond(List.of()).respond(List.of(aToB(202)));

    assertThatThrownBy(
            () ->
                QuotaCrossProcessMysqlTest.awaitLockWait(
                    101L,
                    "tenants",
                    Duration.ofMillis(30),
                    budget -> 202L,
                    ObservationHook.NONE,
                    new ObservationEnv(view, clock, clock::advanceMillis)))
        .isInstanceOf(ObservationBudgetExhausted.class)
        .hasMessageContaining("读取锁视图前（第 2 次）");

    assertThat(view.reads).isEqualTo(1);
    assertThat(view.closed).isEqualTo(1);
  }

  @Test
  void interruptedBackoffFailsClosedAndClosesView() {
    MutableClock clock = new MutableClock();
    FakeView view = new FakeView(clock);
    view.respond(List.of());

    assertThatThrownBy(
            () ->
                QuotaCrossProcessMysqlTest.awaitLockWait(
                    101L,
                    "tenants",
                    Duration.ofSeconds(30),
                    budget -> 202L,
                    ObservationHook.NONE,
                    new ObservationEnv(
                        view,
                        clock,
                        millis -> {
                          throw new InterruptedException("controlled interrupt");
                        })))
        .isInstanceOf(InterruptedException.class)
        .hasMessageContaining("controlled interrupt");

    assertThat(view.reads).isEqualTo(1);
    assertThat(view.closed).isEqualTo(1);
  }

  @Test
  void lockViewSqlFailureFailsClosedWithFirstCause() throws Exception {
    MutableClock clock = new MutableClock();
    FakeView view = new FakeView(clock);
    SQLException failure = new SQLException("controlled view failure", "08S01");
    view.failure = failure;

    try {
      QuotaCrossProcessMysqlTest.awaitLockWait(
          101L,
          "tenants",
          Duration.ofSeconds(30),
          budget -> 202L,
          ObservationHook.NONE,
          env(view, clock));
      fail("锁视图 SQL 失败不得返回成功");
    } catch (SQLException error) {
      // 08S01 原样向上传播：不重试，也不推断“语句未到服务端”。
      assertThat((Throwable) error).isSameAs(failure);
    }
    assertThat(view.closed).isEqualTo(1);
  }

  @Test
  void firstReadMissThenBarrierReleaseThenHitIsDrivenByTheObservationHook() throws Exception {
    // 方法级复刻 hold 用例的“首读 miss → 放行 → 后续 hit”，次序必须由观察函数驱动。
    MutableClock clock = new MutableClock();
    FakeView view = new FakeView(clock);
    view.respond(List.of(aToW(303))).respond(List.of(aToW(303), aToB(202)));
    List<String> events = new ArrayList<>();

    ObservationHook hook =
        (attempt, waits, match) -> {
          if (attempt == 1) {
            assertThat(match).isNull();
            assertThat(waits).isNotEmpty();
            events.add("miss");
          } else if (match != null) {
            events.add("hit");
          }
        };

    LockWait hit =
        QuotaCrossProcessMysqlTest.awaitLockWait(
            101L,
            "tenants",
            Duration.ofSeconds(5),
            budget -> 202L,
            hook,
            new ObservationEnv(view, clock, clock::advanceMillis));

    assertThat(hit.waitingConnection()).isEqualTo(202);
    assertThat(events).containsExactly("miss", "hit");
    assertThat(view.reads).isEqualTo(2);
    assertThat(view.closed).isEqualTo(1);
  }

  // -------------------------------------------------- 生命周期失败关闭（保留 + 预算）

  @Test
  void witnessStartRejectsExhaustedBudgetBeforeOpeningConnection() {
    MutableClock clock = new MutableClock();
    ObservationBudget expired = ObservationBudget.startingNow(clock, Duration.ofMillis(1));
    clock.advanceMillis(10);

    assertThatThrownBy(() -> RowLockWitness.start(2, 5, expired))
        .isInstanceOf(ObservationBudgetExhausted.class)
        .hasMessageContaining("启动行锁见证前");
  }

  @Test
  void startClosesConnectionWhenBudgetExpiresDuringInitialization() throws Exception {
    // 红例（QG4-WITNESS-LIFECYCLE-01）：连接已建立并完成 connection_id 查询后预算才耗尽，
    // 工厂未向调用方返回句柄。此路径必须关闭连接，且不得留下仍存活的见证线程。
    StartFixture fixture = new StartFixture(true, true, false);
    try (AutoCloseable ignored = installStartFixture(fixture)) {
      ObservationBudget budget =
          ObservationBudget.startingNow(fixture.clock, Duration.ofMillis(1));

      assertThatThrownBy(() -> RowLockWitness.start(2, 5, budget))
          .isInstanceOf(ObservationBudgetExhausted.class);

      assertThat(fixture.closed).as("未返回句柄时连接必须关闭").isEqualTo(1);
      assertThat(fixture.worker == null || !fixture.worker.isAlive())
          .as("未返回句柄时不得留下存活的见证线程")
          .isTrue();
    }
  }

  @Test
  void startCleansUpWhenBudgetExpiresAfterThreadStarts() throws Exception {
    // 线程确实已启动并进入 prepareStatement，随后预算耗尽；工厂仍未返回句柄。
    StartFixture fixture = new StartFixture(true, false, false);
    try (AutoCloseable ignored = installStartFixture(fixture)) {
      ObservationBudget budget =
          ObservationBudget.startingNow(fixture.clock, Duration.ofMillis(1));
      RowLockWitness[] returned = new RowLockWitness[1];

      assertThatThrownBy(
              () ->
                  returned[0] =
                      RowLockWitness.start(
                          2, 5, budget, expireAfterThreadStarts(fixture, 20)))
          .isInstanceOf(ObservationBudgetExhausted.class)
          .hasMessageContaining("等待见证语句发出前");

      assertThat(returned[0]).as("失败路径不得交付句柄").isNull();
      assertThat(fixture.worker).isNotNull();
      assertThat(fixture.closed).isEqualTo(1);
      assertThat(fixture.aborted).isEqualTo(1);
      assertThat(fixture.worker.isAlive()).isFalse();
    }
  }

  @Test
  void startCleansUpWhenWitnessDoesNotSubmitWithinBudget() throws Exception {
    // 线程已启动但一直停在 prepareStatement，未在剩余预算内 countDown submitted。
    StartFixture fixture = new StartFixture(true, false, false);
    try (AutoCloseable ignored = installStartFixture(fixture)) {
      ObservationBudget budget =
          ObservationBudget.startingNow(fixture.clock, Duration.ofMillis(50));
      RowLockWitness[] returned = new RowLockWitness[1];

      assertThatThrownBy(
              () ->
                  returned[0] =
                      RowLockWitness.start(2, 5, budget, awaitThreadStarted(fixture)))
          .isInstanceOf(SQLException.class)
          .hasMessageContaining("未在剩余观察预算内发出");

      assertThat(returned[0]).as("超时路径不得交付句柄").isNull();
      assertThat(fixture.worker).isNotNull();
      assertThat(fixture.closed).isEqualTo(1);
      assertThat(fixture.aborted).isEqualTo(1);
      assertThat(fixture.worker.isAlive()).isFalse();
    }
  }

  @Test
  void startInterruptionPreservesFlagAndCleansUp() throws Exception {
    StartFixture fixture = new StartFixture(true, false, false);
    try (AutoCloseable ignored = installStartFixture(fixture)) {
      ObservationBudget budget =
          ObservationBudget.startingNow(fixture.clock, Duration.ofSeconds(30));
      Thread testThread = Thread.currentThread();
      Thread interrupter =
          new Thread(
              () -> {
                try {
                  if (fixture.prepareEntered.await(2, TimeUnit.SECONDS)) testThread.interrupt();
                } catch (InterruptedException interrupted) {
                  Thread.currentThread().interrupt();
                }
              },
              "qg4-start-interrupter");
      interrupter.start();
      try {
        assertThatThrownBy(() -> RowLockWitness.start(2, 5, budget))
            .isInstanceOf(SQLException.class)
            .hasMessageContaining("等待行锁见证启动被中断")
            .cause()
            .isInstanceOf(InterruptedException.class);
        assertThat(Thread.currentThread().isInterrupted())
            .as("启动中断标记必须保持")
            .isTrue();
        assertThat(fixture.closed).isEqualTo(1);
        assertThat(fixture.aborted).isEqualTo(1);
        assertThat(fixture.worker).isNotNull();
        assertThat(fixture.worker.isAlive()).isFalse();
      } finally {
        Thread.interrupted();
        interrupter.join(2_000);
      }
    }
  }

  @Test
  void cleanupFailureDoesNotMaskStartFailure() throws Exception {
    // abort 自身失败时，close() 仍退回 close；原始 ObservationBudgetExhausted 必须保持不变。
    StartFixture fixture = new StartFixture(true, false, true);
    try (AutoCloseable ignored = installStartFixture(fixture)) {
      ObservationBudget budget =
          ObservationBudget.startingNow(fixture.clock, Duration.ofMillis(1));

      assertThatThrownBy(
              () ->
                  RowLockWitness.start(
                      2, 5, budget, expireAfterThreadStarts(fixture, 20)))
          .isInstanceOf(ObservationBudgetExhausted.class)
          .hasMessageContaining("等待见证语句发出前");

      assertThat(fixture.aborted).isEqualTo(1);
      assertThat(fixture.closed).isEqualTo(1);
      assertThat(fixture.worker.isAlive()).isFalse();
    }
  }

  @Test
  void startClosesConnectionWhenInitializationSqlFails() throws Exception {
    StartFixture fixture = new StartFixture(false, false, false);
    try (AutoCloseable ignored = installStartFixture(fixture)) {
      fixture.initFailure = new SQLException("controlled init failure", "08000");
      ObservationBudget budget =
          ObservationBudget.startingNow(fixture.clock, Duration.ofSeconds(5));

      assertThatThrownBy(() -> RowLockWitness.start(2, 5, budget))
          .isSameAs(fixture.initFailure);

      assertThat(fixture.closed).isEqualTo(1);
      assertThat(fixture.worker).isNull();
    }
  }

  @Test
  void successfulStartTransfersOwnershipToCaller() throws Exception {
    StartFixture fixture = new StartFixture(false, false, false);
    try (AutoCloseable ignored = installStartFixture(fixture)) {
      ObservationBudget budget =
          ObservationBudget.startingNow(fixture.clock, Duration.ofSeconds(5));

      RowLockWitness witness = RowLockWitness.start(2, 5, budget);
      assertThat(witness.connectionId()).isEqualTo(303L);
      witness.close();

      assertThat(fixture.aborted).isEqualTo(1);
      assertThat(fixture.closed).isEqualTo(1);
      assertThat(fixture.worker).isNotNull();
      assertThat(fixture.worker.isAlive()).isFalse();
    }
  }

  @Test
  void sqlExceptionFailsClosedInsteadOfReturningSuccess() throws Exception {
    // executeQuery 抛 SQLException 时，awaitTerminal 必须抛出携带首因的 SQLException，
    // 不能像 R3 那样吞掉异常后被调用方当成 grant。
    CountDownLatch entered = new CountDownLatch(1);
    PreparedStatement statement =
        proxyStatement(entered, null, new SQLException("controlled SQL failure"));
    RowLockWitness witness = new RowLockWitness(proxyConnection(statement), 303, 2);
    witnessThread(witness).start();
    assertThat(entered.await(2, TimeUnit.SECONDS)).isTrue();
    assertThatThrownBy(() -> witness.awaitTerminal(System.nanoTime() + TimeUnit.SECONDS.toNanos(10)))
        .isInstanceOf(SQLException.class)
        .hasMessageContaining("行锁见证 SQL 失败")
        .cause()
        .hasMessageContaining("controlled SQL failure");
    witness.close();
  }

  @Test
  void expiredDeadlineFailsClosedWhileQueryStillInFlight() throws Exception {
    // executeQuery 被挂起（模拟仍在等待行锁），deadline 已到期：awaitTerminal 必须抛
    // WitnessTimeoutFailure，线程存活不得被宣称为成功。
    CountDownLatch entered = new CountDownLatch(1);
    CountDownLatch release = new CountDownLatch(1);
    PreparedStatement statement = proxyStatement(entered, release, null);
    RowLockWitness witness = new RowLockWitness(proxyConnection(statement), 303, 2);
    Thread thread = witnessThread(witness);
    thread.start();
    assertThat(entered.await(2, TimeUnit.SECONDS)).isTrue();
    try {
      assertThatThrownBy(() -> witness.awaitTerminal(System.nanoTime()))
          .isInstanceOf(RowLockWitness.WitnessTimeoutFailure.class)
          .hasMessageContaining("未在剩余预算内结束");
      assertThat(thread.isAlive()).isTrue();
    } finally {
      release.countDown();
      witness.close();
      thread.join(2000);
      assertThat(thread.isAlive()).isFalse();
    }
  }

  @Test
  void interruptedWitnessWaitFailsClosed() throws Exception {
    CountDownLatch entered = new CountDownLatch(1);
    CountDownLatch release = new CountDownLatch(1);
    PreparedStatement statement = proxyStatement(entered, release, null);
    RowLockWitness witness = new RowLockWitness(proxyConnection(statement), 303, 2);
    witnessThread(witness).start();
    assertThat(entered.await(2, TimeUnit.SECONDS)).isTrue();
    Thread.currentThread().interrupt();
    try {
      assertThatThrownBy(
              () -> witness.awaitTerminal(System.nanoTime() + TimeUnit.SECONDS.toNanos(10)))
          .isInstanceOf(InterruptedException.class);
    } finally {
      Thread.interrupted();
      release.countDown();
      witness.close();
    }
    assertThat(witness.threadAlive()).isFalse();
  }

  @Test
  void witnessCloseAbortsConnectionAndJoinsThread() throws Exception {
    CountDownLatch entered = new CountDownLatch(1);
    CountDownLatch release = new CountDownLatch(1);
    List<String> closeEvents = new ArrayList<>();
    PreparedStatement statement = proxyStatement(entered, release, null);
    RowLockWitness witness =
        new RowLockWitness(proxyConnection(statement, closeEvents, release), 303, 2);
    Thread thread = witnessThread(witness);
    thread.start();
    assertThat(entered.await(2, TimeUnit.SECONDS)).isTrue();

    witness.close();
    thread.join(2_000);

    assertThat(closeEvents).contains("abort", "close");
    assertThat(thread.isAlive()).isFalse();
  }

  @Test
  void lockWaitTimeoutIsReportedAsOutcomeNotAsSuccess() throws Exception {
    // 服务端 1205 应被分类为 LOCK_WAIT_TIMEOUT，而不是 grant 成功。
    CountDownLatch entered = new CountDownLatch(1);
    SQLException timeout = new SQLException("Lock wait timeout exceeded", "HY000", 1205);
    PreparedStatement statement = proxyStatement(entered, null, timeout);
    RowLockWitness witness = new RowLockWitness(proxyConnection(statement), 303, 2);
    witnessThread(witness).start();
    assertThat(entered.await(2, TimeUnit.SECONDS)).isTrue();
    RowLockWitness.Outcome outcome =
        witness.awaitTerminal(System.nanoTime() + TimeUnit.SECONDS.toNanos(10));
    assertThat(outcome).isEqualTo(RowLockWitness.Outcome.LOCK_WAIT_TIMEOUT);
    SQLException first = witness.firstFailure();
    assertThat(first == timeout).isTrue();
    witness.close();
  }

  // -------------------------------------------------- 受控观察器与 JDBC 代理

  private static LockWait aToB(long waiting) {
    return new LockWait(
        101, waiting, "tenants", "RECORD", "X", "select id from tenants where id=2 for update");
  }

  private static LockWait aToW(long waiting) {
    return aToB(waiting);
  }

  private static ObservationEnv env(FakeView view, MutableClock clock) {
    return new ObservationEnv(view, clock, clock::advanceMillis);
  }

  /** 受控单调时钟：所有“等待”都是数值推进，不产生真实睡眠。 */
  private static final class MutableClock implements NanoClock {
    private long nanos;

    @Override
    public long nanoTime() {
      return nanos;
    }

    void advanceMillis(long millis) {
      nanos += millis * 1_000_000L;
    }
  }

  /** 受控锁视图：按读取次序返回预设结果，可推进时钟或抛出 SQL 失败。 */
  private static final class FakeView implements LockView {
    private final MutableClock clock;
    private final List<List<LockWait>> responses = new ArrayList<>();
    int opened;
    int reads;
    int closed;
    long advanceOnReadMillis;
    SQLException failure;

    FakeView(MutableClock clock) {
      this.clock = clock;
    }

    FakeView respond(List<LockWait> rows) {
      responses.add(rows);
      return this;
    }

    @Override
    public LockViewSession open(ObservationBudget budget) {
      opened++;
      return new LockViewSession() {
        @Override
        public List<LockWait> read(long blockingConnection, ObservationBudget readBudget)
            throws SQLException {
          List<LockWait> rows =
              responses.isEmpty()
                  ? List.of()
                  : responses.get(Math.min(reads, responses.size() - 1));
          reads++;
          if (advanceOnReadMillis > 0) clock.advanceMillis(advanceOnReadMillis);
          if (failure != null) throw failure;
          return rows;
        }

        @Override
        public void close() {
          closed++;
        }
      };
    }
  }

  private static PreparedStatement proxyStatement(
      CountDownLatch entered, CountDownLatch release, SQLException failure) {
    return (PreparedStatement)
        Proxy.newProxyInstance(
            QuotaLockWitnessTest.class.getClassLoader(),
            new Class<?>[] {PreparedStatement.class},
            (proxy, method, args) -> {
              switch (method.getName()) {
                case "executeQuery" -> {
                  entered.countDown();
                  if (failure != null) throw failure;
                  if (release != null) release.await();
                  return null;
                }
                case "close", "isClosed" -> {
                  return method.getName().equals("isClosed");
                }
                default -> {
                  return defaultValue(method.getReturnType());
                }
              }
            });
  }

  private static Connection proxyConnection(PreparedStatement statement) {
    return proxyConnection(statement, new ArrayList<>(), null);
  }

  private static Connection proxyConnection(
      PreparedStatement statement, List<String> events, CountDownLatch releaseOnAbort) {
    return (Connection)
        Proxy.newProxyInstance(
            QuotaLockWitnessTest.class.getClassLoader(),
            new Class<?>[] {Connection.class},
            (proxy, method, args) -> {
              switch (method.getName()) {
                case "prepareStatement" -> {
                  return statement;
                }
                case "abort" -> {
                  events.add("abort");
                  if (releaseOnAbort != null) releaseOnAbort.countDown();
                  return null;
                }
                case "close" -> {
                  events.add("close");
                  return null;
                }
                case "isClosed" -> {
                  return false;
                }
                default -> {
                  return defaultValue(method.getReturnType());
                }
              }
            });
  }

  private static Thread witnessThread(RowLockWitness witness) throws Exception {
    java.lang.reflect.Field field = RowLockWitness.class.getDeclaredField("thread");
    field.setAccessible(true);
    return (Thread) field.get(witness);
  }

  // -------------------------------------------------- 启动所有权夹具（QG-4 R6）

  /** 安装受控 JDBC 启动夹具；返回的 AutoCloseable 负责恢复 URL、注销驱动并清理线程/连接。 */
  private static AutoCloseable installStartFixture(StartFixture fixture) throws Exception {
    DriverManager.registerDriver(fixture);
    String previous = swapSchemaUrl(StartFixture.URL);
    return () -> {
      fixture.close();
      swapSchemaUrl(previous);
      DriverManager.deregisterDriver(fixture);
    };
  }

  private static String swapSchemaUrl(String value) throws Exception {
    java.lang.reflect.Field field =
        QuotaCrossProcessMysqlTest.class.getDeclaredField("schemaUrl");
    field.setAccessible(true);
    String previous = (String) field.get(null);
    field.set(null, value);
    return previous;
  }

  /** 等待见证线程进入 prepareStatement 后把受控时钟推过预算。 */
  private static Runnable expireAfterThreadStarts(StartFixture fixture, long advanceMillis) {
    return () -> {
      awaitThreadStarted(fixture).run();
      fixture.clock.advanceMillis(advanceMillis);
    };
  }

  /** 等待见证线程进入 prepareStatement（不推进时钟）。 */
  private static Runnable awaitThreadStarted(StartFixture fixture) {
    return () -> {
      try {
        if (!fixture.prepareEntered.await(2, TimeUnit.SECONDS))
          throw new AssertionError("见证线程未进入 prepareStatement");
      } catch (InterruptedException interrupted) {
        Thread.currentThread().interrupt();
        throw new AssertionError("等待见证线程被中断", interrupted);
      }
    };
  }

  /**
   * 受控启动夹具：只实现 RowLockWitness.start 使用的 JDBC 面，不连接真实数据库。
   *
   * <p>连接初始化成功并读出 connection_id；见证线程进入 prepareStatement 后由 release 屏障
   * 停住，这样测试可以确定地观察“线程已启动但尚未提交”的窗口。abort/close 会释放屏障并计数。
   */
  private static final class StartFixture implements Driver {
    static final String URL = "jdbc:qg4-start-fixture:test";

    final MutableClock clock = new MutableClock();
    final CountDownLatch prepareEntered = new CountDownLatch(1);
    final CountDownLatch release = new CountDownLatch(1);
    private final boolean expireOnConnectionId;
    private final boolean abortFails;
    private final Connection connection;
    volatile Thread worker;
    volatile int closed;
    volatile int aborted;
    SQLException initFailure;

    StartFixture(boolean blockPrepare, boolean expireOnConnectionId, boolean abortFails) {
      this.expireOnConnectionId = expireOnConnectionId;
      this.abortFails = abortFails;
      ResultSet connectionIdRows =
          rows(
              true,
              () -> {
                if (expireOnConnectionId) clock.advanceMillis(20);
                return 303L;
              });
      ResultSet emptyRows = rows(false, () -> 0L);
      Statement setup =
          proxyOf(
              Statement.class,
              (proxy, method, args) ->
                  method.getName().equals("executeQuery")
                      ? connectionIdRows
                      : defaultValue(method.getReturnType()));
      PreparedStatement waiting =
          proxyOf(
              PreparedStatement.class,
              (proxy, method, args) ->
                  method.getName().equals("executeQuery")
                      ? emptyRows
                      : defaultValue(method.getReturnType()));
      connection =
          proxyOf(
              Connection.class,
              (proxy, method, args) ->
                  switch (method.getName()) {
                    case "createStatement" -> {
                      if (initFailure != null) throw initFailure;
                      yield setup;
                    }
                    case "prepareStatement" -> {
                      worker = Thread.currentThread();
                      prepareEntered.countDown();
                      if (blockPrepare) awaitRelease();
                      yield waiting;
                    }
                    case "abort" -> {
                      aborted++;
                      release.countDown();
                      if (abortFails) throw new SQLException("controlled abort failure");
                      yield null;
                    }
                    case "close" -> {
                      closed++;
                      release.countDown();
                      yield null;
                    }
                    case "isClosed" -> false;
                    default -> defaultValue(method.getReturnType());
                  });
    }

    private void awaitRelease() throws SQLException {
      try {
        if (!release.await(2, TimeUnit.SECONDS)) throw new SQLException("fixture safety deadline");
      } catch (InterruptedException interrupted) {
        Thread.currentThread().interrupt();
        throw new SQLException("fixture wait interrupted", interrupted);
      }
    }

    private static ResultSet rows(boolean present, java.util.function.LongSupplier id) {
      return proxyOf(
          ResultSet.class,
          (proxy, method, args) ->
              switch (method.getName()) {
                case "next" -> present;
                case "getLong" -> id.getAsLong();
                default -> defaultValue(method.getReturnType());
              });
    }

    @Override
    public Connection connect(String url, Properties info) {
      return acceptsURL(url) ? connection : null;
    }

    @Override
    public boolean acceptsURL(String url) {
      return url.startsWith(URL);
    }

    @Override
    public DriverPropertyInfo[] getPropertyInfo(String url, Properties info) {
      return new DriverPropertyInfo[0];
    }

    @Override
    public int getMajorVersion() {
      return 1;
    }

    @Override
    public int getMinorVersion() {
      return 0;
    }

    @Override
    public boolean jdbcCompliant() {
      return false;
    }

    @Override
    public Logger getParentLogger() {
      return Logger.getGlobal();
    }

    void close() {
      release.countDown();
      Thread thread = worker;
      if (thread != null) {
        try {
          thread.join(2_000);
        } catch (InterruptedException interrupted) {
          Thread.currentThread().interrupt();
        }
      }
      try {
        connection.close();
      } catch (SQLException | RuntimeException ignored) {
        // 已关闭
      }
    }
  }

  private static <T> T proxyOf(Class<T> type, java.lang.reflect.InvocationHandler handler) {
    return type.cast(
        Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[] {type}, handler));
  }

  private static Object defaultValue(Class<?> type) {
    if (!type.isPrimitive()) return null;
    if (type == boolean.class) return false;
    if (type == int.class || type == long.class || type == short.class || type == byte.class) return 0;
    if (type == float.class) return 0f;
    if (type == double.class) return 0d;
    return '\0';
  }
}
