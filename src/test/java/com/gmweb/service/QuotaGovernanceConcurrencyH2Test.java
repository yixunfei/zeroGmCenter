package com.gmweb.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.gmweb.model.Tenant;
import com.gmweb.model.TenantQuota;
import com.gmweb.queryexecution.DatasetJob;
import com.gmweb.queryexecution.DatasetJobRepository;
import com.gmweb.queryexecution.DatasetJobStore;
import com.gmweb.repo.TenantQuotaRepository;
import com.gmweb.repo.TenantRepository;
import com.gmweb.security.TenantContext;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 疑问（QUOTA-GOVERNANCE QG-3，设计 R2 §4.3–§4.5、§5、§6、§7.1、§8、§9.1）：在真实数据库连接与真实
 * 事务边界下，额度治理的串行语义是否成立——改额 vs reserve、设置写 vs reserve、双连接共享 D、跨日
 * 退款原子性、以及绕过锁协议的写入是否会暴露为错误而不是被吞并？
 *
 * <p>证据类型：真实 H2（{@code MODE=MySQL}，Flyway 迁移后的 {@code tenants} /
 * {@code tenant_quotas} / {@code dataset_export_usage} / {@code platform_export_settings} /
 * {@code dataset_export_jobs}）上的多连接行为证据。线程交错由 {@link CountDownLatch} 与
 * {@link CyclicBarrier} 受控，不以固定 sleep 或线程调度推断阻塞：等待方由 H2 的
 * {@code INFORMATION_SCHEMA.SESSIONS} 证明为 {@code BLOCKED}、{@code BLOCKER_ID} 指向持有方且
 * {@code EXECUTING_STATEMENT} 为锁定 SQL；释放后验证后续状态。
 *
 * <p>反例口径：上下文把遗留键 {@code app.data-platform.export.daily-rows} 设为 5，低于本类所有成功
 * 用例；任何仍按实例配置裁决的实现都会在 {@code reserve(80)} 处失败。MySQL 方言门禁在
 * {@code QuotaDialectGateMysqlTest} 单独执行，本类不冒充跨数据库证据。
 */
@TestMethodOrder(MethodOrderer.Random.class)
@SpringBootTest(
    properties = {
      "spring.datasource.url=jdbc:h2:mem:quota-governance-qg3;MODE=MySQL;DB_CLOSE_DELAY=-1",
      "spring.datasource.hikari.connection-init-sql=SET LOCK_TIMEOUT 10000",
      "app.auth.rate-limit=1000",
      "app.data-platform.worker.enabled=false",
      "app.data-platform.export.max-rows=5",
      "app.data-platform.export.daily-rows=5",
      "app.data-platform.export.max-bytes=1024",
      "app.platform.query.approval-approved-ttl-seconds=3600"
    })
class QuotaGovernanceConcurrencyH2Test {
  private static final String KEY = "export_rows_per_day";
  private static final String ACTOR = "qg3-concurrency";
  private static final long SEED = 1_000_000L;
  private static final long WAIT_SECONDS = 10L;

  @Autowired DailyExportQuota quota;
  @Autowired PlatformExportSettingsStore settings;
  @Autowired TenantAdminService admin;
  @Autowired TenantRowLock tenantLock;
  @Autowired TenantQuotaRepository quotaRows;
  @Autowired TenantRepository tenants;
  @Autowired DatasetJobRepository jobs;
  @Autowired DatasetJobStore store;
  @Autowired JdbcTemplate jdbc;
  @Autowired PlatformTransactionManager txManager;

  private TransactionTemplate transactions;
  private ExecutorService pool;
  private long tenant;
  private String day;

  @BeforeEach
  void setUp() throws Exception {
    transactions = new TransactionTemplate(txManager);
    pool = Executors.newFixedThreadPool(4);
    jdbc.update("delete from dataset_execution_jobs");
    jdbc.update("delete from dataset_export_usage");
    jdbc.update("delete from tenant_quotas");
    jdbc.update("delete from audit_logs");
    jdbc.update("delete from platform_export_settings_history");
    resetSettingsRow();
    tenant = newTenant("qg3-concurrency");
    day = DailyExportQuota.today();
  }

  @AfterEach
  void tearDown() throws Exception {
    pool.shutdownNow();
  }

  // --------------------------------------------------------------------------------- M7

  /**
   * M7 正例（并发）：reserve 持租户行锁期间，改额只能等待；reserve 提交后改额必须看到含该增量的
   * 今日用量。若改额没有租户锁（治理前形态），它会读到旧用量 800 并成功把限额降到 900，而账本随后
   * 停在 1300——这正是本用例要排除的双旧快照。
   */
  @Test
  void setQuotaWaitsForTheInFlightReserveAndSeesItsCommittedUsage() throws Exception {
    seedQuota(2_000, true);
    seedDefault(2_000);
    reserve(800);

    CountDownLatch holdsTenantLock = new CountDownLatch(1);
    CountDownLatch releaseReserve = new CountDownLatch(1);
    AtomicLong holderSession = new AtomicLong();
    Future<Throwable> reserveFuture =
        pool.submit(
            () -> {
              try {
                transactions.executeWithoutResult(
                    status -> {
                      TenantContext.set(tenant);
                      try {
                        tenantLock.lock(tenant);
                        holderSession.set(
                            jdbc.queryForObject("select session_id()", Long.class));
                        holdsTenantLock.countDown();
                        awaitInsideTransaction(releaseReserve);
                        quota.reserve(tenant, day, 500);
                      } finally {
                        TenantContext.clear();
                      }
                    });
                return null;
              } catch (Throwable error) {
                return error;
              }
            });
    assertThat(await(holdsTenantLock)).isTrue();

    Future<Throwable> setQuotaFuture =
        pool.submit(
            () -> {
              try {
                setQuota(900, true);
                return null;
              } catch (Throwable error) {
                return error;
              }
            });

    BlockedSession blocked =
        awaitBlockedSession(holderSession.get(), "from tenants", setQuotaFuture, "改额等待租户行锁");
    assertThat(blocked.statement()).containsIgnoringCase("for update");

    releaseReserve.countDown();
    assertThat(awaitOutcome(reserveFuture, "在途 reserve")).isNull();

    Throwable outcome = awaitOutcome(setQuotaFuture, "改额");
    assertThat(outcome).isInstanceOf(IllegalStateException.class);
    assertThat(outcome).hasMessageContaining("below current usage");
    assertThat(usedOn(day)).isEqualTo(1_300);
    assertThat(quotaLimit()).isEqualTo(2_000);
  }

  /** M7 另一方向（串行）：改额先提交 → 后续 reserve 立即使用新限额，不追溯已提交用量。 */
  @Test
  void aCommittedSetQuotaIsUsedByTheNextReserve() throws Exception {
    seedQuota(2_000, true);
    seedDefault(2_000);
    reserve(800);

    setQuota(900, true);

    assertThatThrownBy(() -> reserve(200))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("额度");
    assertThat(usedOn(day)).isEqualTo(800);
    assertThat(quotaLimit()).isEqualTo(900);
  }

  /**
   * 反例对照（test-only 旧方法体复刻）：QG-2 之前的 {@code setQuota} 不取租户锁——先读 quota 行、
   * 再读今日用量、最后 save。这里按该次序复刻，并让 reserve 在其“读用量之后、save 之前”提交，
   * 观察双旧快照：最终 {@code limit_value < used_rows}。
   *
   * <p>本用例断言的是“旧形态确实可复现缺陷”，不是当前实现的期望行为；当前实现由
   * {@link #setQuotaWaitsForTheInFlightReserveAndSeesItsCommittedUsage()} 证明不可能进入该状态。
   * 真实的修复前红证据见 QG-2 D01 的 {@code logs/red-01.log}（历史证据，不冒充本轮执行）。
   */
  @Test
  void legacySetQuotaBodyWithoutTheTenantLockReproducesTheDoubleOldSnapshot() throws Exception {
    seedQuota(2_000, true);
    seedDefault(2_000);
    reserve(800);

    CountDownLatch readOldUsage = new CountDownLatch(1);
    CountDownLatch releaseLegacy = new CountDownLatch(1);
    Future<Throwable> legacy =
        pool.submit(
            () -> {
              try {
                transactions.executeWithoutResult(
                    status -> {
                      long limit =
                          quotaRows.findByTenantIdAndQuotaKey(tenant, KEY).orElseThrow()
                              .getLimitValue();
                      long used = usedOn(day);
                      assertThat(limit).isEqualTo(2_000);
                      assertThat(used).isEqualTo(800);
                      readOldUsage.countDown();
                      awaitInsideTransaction(releaseLegacy);
                      if (900 >= used)
                        jdbc.update(
                            "update tenant_quotas set limit_value=?, updated_at=current_timestamp"
                                + " where tenant_id=? and quota_key=?",
                            900,
                            tenant,
                            KEY);
                    });
                return null;
              } catch (Throwable error) {
                return error;
              }
            });
    assertThat(await(readOldUsage)).isTrue();

    reserve(500);
    assertThat(usedOn(day)).isEqualTo(1_300);

    releaseLegacy.countDown();
    assertThat(legacy.get(WAIT_SECONDS, TimeUnit.SECONDS)).isNull();

    assertThat(quotaLimit()).isEqualTo(900);
    assertThat(quotaLimit()).isLessThan(usedOn(day));
  }

  // -------------------------------------------------------------------------------- M11

  /**
   * M11 正向：reserve 已持设置行锁时，设置写只能等待；reserve 以旧 D 提交，设置写随后提交新 D，
   * 之后的 reserve 使用新 D。设置写的 history 记录旧值/新值/版本，同事务。
   */
  @Test
  void settingsWriteWaitsForAReserveHoldingTheSettingsRowLock() throws Exception {
    seedDefault(1_000);

    CountDownLatch holdsSettings = new CountDownLatch(1);
    CountDownLatch releaseReserve = new CountDownLatch(1);
    AtomicLong holderSession = new AtomicLong();
    Future<Throwable> reserveFuture =
        pool.submit(
            () -> {
              try {
                transactions.executeWithoutResult(
                    status -> {
                      TenantContext.set(tenant);
                      try {
                        tenantLock.lock(tenant);
                        long frozen = settings.lockedDailyDefaultRows();
                        assertThat(frozen).isEqualTo(1_000);
                        holderSession.set(
                            jdbc.queryForObject("select session_id()", Long.class));
                        holdsSettings.countDown();
                        awaitInsideTransaction(releaseReserve);
                        quota.reserve(tenant, day, 400);
                      } finally {
                        TenantContext.clear();
                      }
                    });
                return null;
              } catch (Throwable error) {
                return error;
              }
            });
    assertThat(await(holdsSettings)).isTrue();

    Future<Throwable> writeFuture =
        pool.submit(
            () -> {
              try {
                settings.updateDailyDefaultRows(100, "qg3-ops", "M11");
                return null;
              } catch (Throwable error) {
                return error;
              }
            });

    BlockedSession blocked =
        awaitBlockedSession(
            holderSession.get(),
            "from platform_export_settings",
            writeFuture,
            "设置写等待设置行锁");
    assertThat(blocked.statement()).containsIgnoringCase("for update");

    releaseReserve.countDown();
    assertThat(awaitOutcome(reserveFuture, "在途 reserve")).isNull();
    assertThat(awaitOutcome(writeFuture, "设置写")).isNull();

    assertThat(usedOn(day)).isEqualTo(400);
    assertThat(dailyDefaultRows()).isEqualTo(100);
    assertThat(settingsVersion()).isEqualTo(2);
    assertThat(historyRows()).isEqualTo(1);
    assertThat(
            jdbc.queryForObject(
                "select old_daily_default_rows from platform_export_settings_history", Long.class))
        .isEqualTo(1_000);

    assertThatThrownBy(() -> reserve(1))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("额度");
    assertThat(usedOn(day)).isEqualTo(400);
  }

  /** M11 反向：设置写持有设置行锁时，reserve 在取得租户锁后等待设置行；提交后按新 D 裁决并回滚写入。 */
  @Test
  void reserveWaitsForACommittedSettingsWrite() throws Exception {
    seedDefault(1_000);

    CountDownLatch holdsSettings = new CountDownLatch(1);
    CountDownLatch releaseWrite = new CountDownLatch(1);
    AtomicLong holderSession = new AtomicLong();
    Future<Throwable> writeFuture =
        pool.submit(
            () -> {
              try {
                transactions.executeWithoutResult(
                    status -> {
                      jdbc.queryForObject(
                          "select daily_default_rows from platform_export_settings where id=1 for update",
                          Long.class);
                      holderSession.set(
                          jdbc.queryForObject("select session_id()", Long.class));
                      holdsSettings.countDown();
                      awaitInsideTransaction(releaseWrite);
                      jdbc.update(
                          "update platform_export_settings set daily_default_rows=50,"
                              + " version=version+1 where id=1");
                    });
                return null;
              } catch (Throwable error) {
                return error;
              }
            });
    assertThat(await(holdsSettings)).isTrue();

    Future<Throwable> reserveFuture =
        pool.submit(
            () -> {
              try {
                reserve(60);
                return null;
              } catch (Throwable error) {
                return error;
              }
            });

    BlockedSession blocked =
        awaitBlockedSession(
            holderSession.get(),
            "from platform_export_settings",
            reserveFuture,
            "reserve 等待设置行锁");
    assertThat(blocked.statement()).containsIgnoringCase("for update");

    releaseWrite.countDown();
    assertThat(awaitOutcome(writeFuture, "设置写持有方")).isNull();

    Throwable outcome = awaitOutcome(reserveFuture, "reserve");
    assertThat(outcome).isInstanceOf(IllegalStateException.class);
    assertThat(outcome).hasMessageContaining("额度");
    assertThat(usageRows()).isZero();
  }

  /** M13：设置行缺失时，两个租户的并发 reserve 都必须失败关闭——不回退实例配置、不伪装成超限、不写 usage。 */
  @Test
  void missingSettingsRowFailsClosedForConcurrentTenants() throws Exception {
    long otherTenant = newTenant("qg3-missing");
    jdbc.update("delete from platform_export_settings");
    try {
      CyclicBarrier barrier = new CyclicBarrier(2);
      Future<Throwable> first = pool.submit(() -> attemptReserve(tenant, 10, barrier));
      Future<Throwable> second = pool.submit(() -> attemptReserve(otherTenant, 10, barrier));

      assertThat(first.get(WAIT_SECONDS, TimeUnit.SECONDS))
          .isInstanceOf(PlatformExportSettingsException.class)
          .isNotInstanceOf(IllegalStateException.class);
      assertThat(second.get(WAIT_SECONDS, TimeUnit.SECONDS))
          .isInstanceOf(PlatformExportSettingsException.class)
          .isNotInstanceOf(IllegalStateException.class);
      assertThat(usageRows()).isZero();
    } finally {
      resetSettingsRow();
    }
  }

  // --------------------------------------------------------------------------- M12 / M15

  /**
   * M12：两个连接（两个“实例”）共享同一行 D=100；两次并发 reserve(80) 合计不得超过 100。
   * 上下文遗留配置为 5，因此任何按实例配置裁决的实现都会两次都失败。
   */
  @Test
  void twoConnectionsShareOneDefaultAndCannotExceedIt() throws Exception {
    seedDefault(100);
    CyclicBarrier barrier = new CyclicBarrier(2);

    Future<Throwable> first = pool.submit(() -> attemptReserve(tenant, 80, barrier));
    Future<Throwable> second = pool.submit(() -> attemptReserve(tenant, 80, barrier));

    List<Throwable> outcomes = new ArrayList<>();
    outcomes.add(first.get(WAIT_SECONDS, TimeUnit.SECONDS));
    outcomes.add(second.get(WAIT_SECONDS, TimeUnit.SECONDS));

    assertThat(outcomes).filteredOn(error -> error == null).hasSize(1);
    assertThat(outcomes)
        .filteredOn(error -> error != null)
        .singleElement()
        .isInstanceOf(IllegalStateException.class)
        .satisfies(error -> assertThat(error).hasMessageContaining("额度"));
    assertThat(usedOn(day)).isEqualTo(80);
  }

  /** M15：有效额度 = min(limit, D)；D 收紧不重写 limit_value，也不追溯已提交用量。 */
  @Test
  void tenantLimitAndSharedDefaultIntersectWithoutRewritingTheLimitValue() throws Exception {
    seedQuota(60, true);
    seedDefault(100);

    reserve(60);
    assertThatThrownBy(() -> reserve(1)).hasMessageContaining("额度");
    assertThat(quotaLimit()).isEqualTo(60);

    seedDefault(50);
    assertThatThrownBy(() -> reserve(1)).hasMessageContaining("额度");
    assertThat(quotaLimit()).isEqualTo(60);
    assertThat(usedOn(day)).isEqualTo(60);
  }

  /** 显示副本不是裁决输入：used_value 被改旧后，reserve 仍按 usage 真源判断，不会因副本偏低而放行。 */
  @Test
  void staleDisplayCopyDoesNotDecideTheReserve() throws Exception {
    seedQuota(1_000, true);
    seedDefault(1_000);
    reserve(60);
    jdbc.update(
        "update tenant_quotas set used_value=0 where tenant_id=? and quota_key=?", tenant, KEY);

    assertThatThrownBy(() -> reserve(950))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("额度");
    assertThat(usedOn(day)).isEqualTo(60);
  }

  // ------------------------------------------------------------------------ R1 / R2 / X3 / X7

  /** R1/R2：重复退款只生效一次；第二次条件 UPDATE 0 行 → 受控失败；used_rows 不会变成负数。 */
  @Test
  void repeatedReleaseRefundsOnceAndNeverGoesNegative() throws Exception {
    reserve(100);

    quota.release(tenant, day, 100);
    assertThat(usedOn(day)).isZero();

    assertThatThrownBy(() -> quota.release(tenant, day, 100))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("回收");
    assertThat(usedOn(day)).isZero();

    int changed =
        jdbc.update(
            "update dataset_export_usage set used_rows=used_rows-1 where tenant_id=?"
                + " and usage_day=? and used_rows>=1",
            tenant,
            day);
    assertThat(changed).isZero();
    assertThat(usedOn(day)).isZero();
  }

  /**
   * X3/X7 原子性：恢复分支的“旧日退款”和“任务行改写到新尝试”在同一事务。外层事务失败时两者一起
   * 回滚——任务仍是原 RUNNING/旧 token/旧记账日/原 rowCount，旧日账本仍是 12，可再次恢复。
   */
  @Test
  void recoveryRollsBackTheRefundTogetherWithTheJobRowWhenTheTransactionFails() throws Exception {
    String yesterday = java.time.LocalDate.now(java.time.ZoneOffset.UTC).minusDays(1).toString();
    reserveOn(yesterday, 12);
    DatasetJob job = running(yesterday, 12);
    String token = job.getLeaseToken();
    expireLease(job);

    assertThatThrownBy(
            () ->
                transactions.executeWithoutResult(
                    status -> {
                      DatasetJob claimed = store.claim(job.getId());
                      assertThat(claimed).isNotNull();
                      assertThat(usedOn(yesterday)).as("事务内退款已生效").isZero();
                      throw new IllegalStateException("外层失败");
                    }))
        .isInstanceOf(IllegalStateException.class)
        .hasMessage("外层失败");

    assertThat(usedOn(yesterday)).isEqualTo(12);
    DatasetJob unchanged = jobs.findById(job.getId()).orElseThrow();
    assertThat(unchanged.getStatus()).isEqualTo("RUNNING");
    assertThat(unchanged.getLeaseToken()).isEqualTo(token);
    assertThat(unchanged.getQuotaDay()).isEqualTo(yesterday);
    assertThat(unchanged.getAttempts()).isEqualTo(1);
    assertThat(unchanged.getRowCount()).isEqualTo(12);

    DatasetJob retried = store.claim(job.getId());
    assertThat(retried).isNotNull();
    assertThat(retried.getQuotaDay()).isEqualTo(day);
    assertThat(usedOn(yesterday)).isZero();
  }

  /**
   * 主键冲突不得被吞并为成功：当写入方绕过租户锁协议（本用例以一条独立自动提交连接模拟）抢先建行，
   * 同一 (tenant_id, usage_day) 的 INSERT 必须把数据库异常原样抛出，事务整体回滚，且错误不被改写成
   * “额度已用完”。
   */
  @Test
  void usagePrimaryKeyConflictFromABypassingWriterPropagates() throws Exception {
    CountDownLatch countedEmpty = new CountDownLatch(1);
    CountDownLatch releaseInsert = new CountDownLatch(1);
    Future<Throwable> protocolWriter =
        pool.submit(
            () -> {
              try {
                transactions.executeWithoutResult(
                    status -> {
                      tenantLock.lock(tenant);
                      long count =
                          jdbc.queryForObject(
                              "select count(*) from dataset_export_usage where tenant_id=?"
                                  + " and usage_day=?",
                              Long.class,
                              tenant,
                              day);
                      assertThat(count).isZero();
                      countedEmpty.countDown();
                      awaitInsideTransaction(releaseInsert);
                      jdbc.update(
                          "insert into dataset_export_usage(tenant_id,usage_day,used_rows)"
                              + " values(?,?,0)",
                          tenant,
                          day);
                    });
                return null;
              } catch (Throwable error) {
                return error;
              }
            });
    assertThat(await(countedEmpty)).isTrue();

    jdbc.update(
        "insert into dataset_export_usage(tenant_id,usage_day,used_rows) values(?,?,0)", tenant, day);
    releaseInsert.countDown();

    Throwable outcome = protocolWriter.get(WAIT_SECONDS, TimeUnit.SECONDS);
    assertThat(outcome).isInstanceOf(DataAccessException.class);
    assertThat(outcome).isNotInstanceOf(IllegalStateException.class);
    assertThat(usageRows()).isEqualTo(1);
    assertThat(usedOn(day)).isZero();
  }

  /**
   * 事务绑定证据（本类其余原子性断言的前提）：同一 {@link TransactionTemplate} 内，JdbcTemplate 写入与
   * JPA 仓储写入必须共享同一事务——外层失败时两者一起回滚。
   */
  @Test
  void jdbcAndJpaRepositoryWritesShareOneTransaction() throws Exception {
    assertThatThrownBy(
            () ->
                transactions.executeWithoutResult(
                    status -> {
                      jdbc.update(
                          "update platform_export_settings set daily_default_rows=777 where id=1");
                      TenantQuota row = new TenantQuota();
                      row.setTenantId(tenant);
                      row.setQuotaKey(KEY);
                      row.setLimitValue(42);
                      row.setUsedValue(0);
                      row.setEnforced(true);
                      row.setUpdatedAt(Instant.now());
                      quotaRows.saveAndFlush(row);
                      throw new IllegalStateException("abort");
                    }))
        .isInstanceOf(IllegalStateException.class)
        .hasMessage("abort");

    assertThat(dailyDefaultRows()).isEqualTo(SEED);
    assertThat(quotaRows.findByTenantIdAndQuotaKey(tenant, KEY)).isEmpty();
  }

  // ---------------------------------------------------------------------------------- helpers

  private Throwable attemptReserve(long tenantId, long rows, CyclicBarrier barrier) {
    try {
      barrier.await(WAIT_SECONDS, TimeUnit.SECONDS);
      quota.reserve(tenantId, day, rows);
      return null;
    } catch (Throwable error) {
      return error;
    }
  }

  private void reserve(long rows) {
    quota.reserve(tenant, day, rows);
  }

  private void reserveOn(String quotaDay, long rows) {
    quota.reserve(tenant, quotaDay, rows);
  }

  private void setQuota(long limit, boolean enforced) {
    TenantContext.set(tenant);
    try {
      admin.setQuota(KEY, limit, enforced, ACTOR);
    } finally {
      TenantContext.clear();
    }
  }

  private long newTenant(String prefix) {
    Tenant row = new Tenant();
    row.setTenantKey(prefix + "-" + UUID.randomUUID());
    row.setName(prefix);
    return tenants.saveAndFlush(row).getId();
  }

  /**
   * 每个用例都恢复完整设置行初始状态（值、版本、更新时间、操作者），而不只是 daily_default_rows。
   * 设置行可能被“缺失行”用例删除：这里用 update-then-insert 的可移植写法恢复，避免依赖测试执行顺序，
   * 也不引入方言专有 UPSERT。
   */
  private void resetSettingsRow() {
    int changed =
        jdbc.update(
            "update platform_export_settings set daily_default_rows=?, version=1,"
                + " updated_at=current_timestamp, updated_by=? where id=1",
            SEED,
            "test-restore");
    if (changed == 0)
      jdbc.update(
          "insert into platform_export_settings"
              + "(id,daily_default_rows,version,updated_at,updated_by)"
              + " values(1,?,1,current_timestamp,'test-restore')",
          SEED);
  }

  /** 只改裁决值 D，保留当前 version；用例自身需要初始 version 时由 {@link #resetSettingsRow()} 保证。 */
  private void seedDefault(long rows) {
    int changed =
        jdbc.update("update platform_export_settings set daily_default_rows=? where id=1", rows);
    if (changed == 0)
      jdbc.update(
          "insert into platform_export_settings"
              + "(id,daily_default_rows,version,updated_at,updated_by)"
              + " values(1,?,1,current_timestamp,'test-restore')",
          rows);
  }

  private static Throwable awaitOutcome(Future<Throwable> future, String operation)
      throws Exception {
    try {
      return future.get(WAIT_SECONDS, TimeUnit.SECONDS);
    } catch (TimeoutException timeout) {
      throw new AssertionError(
          operation + " 未在 " + WAIT_SECONDS + "s 内返回；不能把未完成当作锁等待", timeout);
    }
  }

  /**
   * 轮询 H2 的 {@code INFORMATION_SCHEMA.SESSIONS}，直到等待方会话确实被持有方会话阻塞。返回的
   * {@code BLOCKED} 行是数据库侧证据：线程尚未运行、尚未建立连接或锁定 SQL 尚未发出时不会出现
   * 该行；若等待方在诊断出现前已完成，用例失败。20 ms 只是轮询间隔，不用于推断阻塞。
   */
  private BlockedSession awaitBlockedSession(
      long holderSession, String expectedSqlFragment, Future<?> waiter, String operation)
      throws Exception {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(WAIT_SECONDS);
    String expected = expectedSqlFragment.toLowerCase(Locale.ROOT);
    while (System.nanoTime() < deadline) {
      List<BlockedSession> blocked =
          jdbc.query(
              "select session_id, session_state, blocker_id, executing_statement"
                  + " from information_schema.sessions where blocker_id=?",
              (rs, rowNum) ->
                  new BlockedSession(
                      rs.getLong(1), rs.getString(2), rs.getLong(3), rs.getString(4)),
              holderSession);
      for (BlockedSession row : blocked) {
        String statement = row.statement() == null ? "" : row.statement().toLowerCase(Locale.ROOT);
        if ("BLOCKED".equals(row.state()) && statement.contains(expected)) {
          System.out.println(
              "[qg3-lock-wait] "
                  + operation
                  + " observed session="
                  + row.sessionId()
                  + ", state="
                  + row.state()
                  + ", blocker="
                  + row.blockerId()
                  + ", statement="
                  + firstLine(row.statement()));
          return row;
        }
      }
      if (waiter.isDone())
        throw new AssertionError(
            operation + " 在数据库会话诊断出现前已完成；不能证明它等待过持有方");
      Thread.sleep(20L);
    }
    throw new AssertionError(
        operation + " 未在 " + WAIT_SECONDS + "s 内出现 BLOCKED 会话（holder=" + holderSession + "）");
  }

  private record BlockedSession(long sessionId, String state, long blockerId, String statement) {}

  private static String firstLine(String message) {
    int newline = message.indexOf('\n');
    return newline < 0 ? message : message.substring(0, newline);
  }

  private void seedQuota(long limit, boolean enforced) {
    TenantQuota row = new TenantQuota();
    row.setTenantId(tenant);
    row.setQuotaKey(KEY);
    row.setLimitValue(limit);
    row.setUsedValue(0);
    row.setEnforced(enforced);
    row.setUpdatedAt(Instant.now());
    quotaRows.saveAndFlush(row);
  }

  private long quotaLimit() {
    return jdbc.queryForObject(
        "select limit_value from tenant_quotas where tenant_id=? and quota_key=?",
        Long.class,
        tenant,
        KEY);
  }

  private long dailyDefaultRows() {
    return jdbc.queryForObject(
        "select daily_default_rows from platform_export_settings where id=1", Long.class);
  }

  private long settingsVersion() {
    return jdbc.queryForObject(
        "select version from platform_export_settings where id=1", Long.class);
  }

  private long historyRows() {
    return jdbc.queryForObject("select count(*) from platform_export_settings_history", Long.class);
  }

  private long usedOn(String quotaDay) {
    return jdbc.queryForObject(
        "select coalesce(sum(used_rows),0) from dataset_export_usage"
            + " where tenant_id=? and usage_day=?",
        Long.class,
        tenant,
        quotaDay);
  }

  private long usageRows() {
    return jdbc.queryForObject(
        "select count(*) from dataset_export_usage where tenant_id=?", Long.class, tenant);
  }

  private DatasetJob running(String quotaDay, long rowCount) {
    DatasetJob job = new DatasetJob();
    job.setTenantId(tenant);
    job.setGameId(1L);
    job.setOwner("qg3-owner");
    job.setQuestionId(1L);
    job.setQuestionVersion(0);
    job.setName("QG-3 concurrency");
    job.setRequestKey(UUID.randomUUID().toString());
    job.setSpecJson("{}");
    job.setPolicyStamp("qg3-stamp");
    job.setStatus("RUNNING");
    job.setLeaseToken(UUID.randomUUID().toString());
    job.setLeaseUntil(Instant.now().plusSeconds(120));
    job.setAttempts(1);
    job.setRowCount(rowCount);
    job.setByteCount(0);
    job.setQuotaDay(quotaDay);
    job.setQuotaTracked(true);
    job.setAllowedMaxRows(500L);
    job.setAllowedMaxBytes(4096L);
    return jobs.saveAndFlush(job);
  }

  private void expireLease(DatasetJob job) {
    job.setLeaseUntil(Instant.now().minusSeconds(1));
    jobs.saveAndFlush(job);
  }

  private static boolean await(CountDownLatch latch) {
    try {
      return latch.await(WAIT_SECONDS, TimeUnit.SECONDS);
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException(interrupted);
    }
  }

  /** 事务内阻塞等待：只用于受控交错，不参与调度猜测。 */
  private static void awaitInsideTransaction(CountDownLatch latch) {
    if (!await(latch)) throw new IllegalStateException("受控事件未在限定时间内到达");
  }
}
