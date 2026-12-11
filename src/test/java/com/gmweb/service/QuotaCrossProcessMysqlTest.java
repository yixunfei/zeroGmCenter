package com.gmweb.service;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.json.JsonMapper;
import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.File;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.net.URI;
import java.net.URISyntaxException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.jar.Attributes;
import java.util.jar.JarFile;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

/**
 * 跨进程/跨实例数据库竞争（QUOTA-GOVERNANCE QG-4 R1，设计 R2 §4.7–§4.8、§9.1）。
 *
 * <p>疑问：当两个独立的操作系统进程各自拥有 Spring 上下文、连接池和事务时，数据库真源是否仍然
 * 只允许一个进程成功预占同一份日额度，并且改额与 reserve 的锁序跨进程成立？
 *
 * <p>证据类型：真实 MySQL 8.x + 独立 schema + {@link ProcessBuilder} 启动的独立 JVM worker。
 * 竞争是否“在数据库中等待”只由 {@code performance_schema.data_lock_waits} / {@code data_locks}
 * 与等待线程当前 SQL 证明；不把 JVM 内 latch、时间间隔或线程调度当作锁证据（观察器只用有界退避
 * 节流短查询，退避时长不进入任何断言）。
 *
 * <p>反例保持 test-only：{@code legacy-*} 场景复刻 QG 之前的无锁/读后写形态，只用于证明缺少锁
 * 协定时可以构造双倍用量或双旧快照，不进入生产代码。
 */
@EnabledIfEnvironmentVariable(named = "GM_PLATFORM_MYSQL", matches = ".+")
@Timeout(180)
class QuotaCrossProcessMysqlTest {
  private static final String SCHEMA_PREFIX = "QG4_D01_";
  private static final String SCHEMA =
      SCHEMA_PREFIX + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
  private static final String KEY = "export_rows_per_day";
  private static final long WAIT_SECONDS = 60L;
  /**
   * 测试观察器内锁视图短查询的退避（R5 明确替代 R4 的“禁止一切固定间隔轮询”）：单次 50–200ms，
   * 始终受同一总 deadline 约束，不忙等。退避只用于节流，**不是锁证据**；证据只来自
   * {@code performance_schema.data_lock_waits} 中按真实身份匹配到的行。
   */
  static final long OBSERVATION_BACKOFF_FIRST_MILLIS = 50L;

  static final long OBSERVATION_BACKOFF_MAX_MILLIS = 200L;
  /** 见证连接清理的 join 上限：清理预算单列，不占观察预算，也不参与任何成功判定。 */
  static final long WITNESS_CLEANUP_MILLIS = 5_000L;
  /** 锁视图查询：blocker 过滤后，由调用方再按 waiter 身份、表与 SQL 判定真实等待。 */
  private static final String LOCK_WAIT_SQL =
      "select bt.PROCESSLIST_ID blocking_conn, rt.PROCESSLIST_ID waiting_conn,"
          + " r.OBJECT_NAME object_name, r.LOCK_TYPE lock_type, r.LOCK_MODE lock_mode,"
          + " (select e.SQL_TEXT from performance_schema.events_statements_current e"
          + "   where e.THREAD_ID=r.THREAD_ID) waiting_sql"
          + " from performance_schema.data_lock_waits w"
          + " join performance_schema.data_locks r"
          + "   on r.ENGINE_LOCK_ID=w.REQUESTING_ENGINE_LOCK_ID"
          + " join performance_schema.data_locks b"
          + "   on b.ENGINE_LOCK_ID=w.BLOCKING_ENGINE_LOCK_ID"
          + " join performance_schema.threads rt on rt.THREAD_ID=r.THREAD_ID"
          + " join performance_schema.threads bt on bt.THREAD_ID=b.THREAD_ID"
          + " where bt.PROCESSLIST_ID=?";

  private static String adminUrl;
  private static String schemaUrl;
  private static String username;
  private static String password;
  private static String passwordFile;
  private static long tenantId;
  private static String workerClasspath;
  private static Path workerLogDir;

  @BeforeAll
  static void createSchemaMigrateOnceAndSeedTenant() throws Exception {
    JsonNode descriptor =
        JsonMapper.builder()
            .build()
            .readTree(Path.of(System.getenv("GM_PLATFORM_MYSQL")).toFile());
    adminUrl = descriptor.get("url").asText();
    username = descriptor.get("username").asText();
    passwordFile = descriptor.get("passwordFile").asText();
    password = Files.readString(Path.of(passwordFile)).trim();

    try (Connection connection = admin();
        Statement statement = connection.createStatement()) {
      statement.executeUpdate("CREATE SCHEMA `" + SCHEMA + "`");
    }
    schemaUrl = baseUrl(adminUrl) + "/" + SCHEMA + "?useSSL=false&allowPublicKeyRetrieval=true";

    // 整个 schema 只迁移一次；worker 关闭 Flyway，不再重复迁移（设计 R2 §7 的 P1 边界）。
    Flyway.configure()
        .dataSource(schemaUrl, username, password)
        .locations("classpath:db/migration", "classpath:db/vendor/mysql")
        .load()
        .migrate();

    tenantId = insertTenant();
    System.out.println(
        "[qg4] schema="
            + SCHEMA
            + " tenantId="
            + tenantId
            + " visible="
            + scalar("select count(*) from tenants where id=?", tenantId));
    workerClasspath = workerClasspath();
    // worker 日志跟随本次构建目录（-Dgm.build.directory），不写死任何历史 target：
    // 否则不同轮次的 worker 输出会落进同一目录，R3 证据会混入 R1/R2 记录。
    workerLogDir = buildDirectory().resolve("worker-logs");
    Files.createDirectories(workerLogDir);
  }

  @AfterAll
  static void dropSchemaAndVerifyNoResidue() throws Exception {
    try (Connection connection = admin();
        Statement statement = connection.createStatement()) {
      statement.executeUpdate("DROP SCHEMA IF EXISTS `" + SCHEMA + "`");
      try (ResultSet rows =
          statement.executeQuery(
              "select count(*) from information_schema.schemata where schema_name like '"
                  + SCHEMA_PREFIX
                  + "%'")) {
        rows.next();
        assertThat(rows.getLong(1)).as("QG-4 测试 schema 必须清理干净").isZero();
      }
    }
  }

  @BeforeEach
  void resetQuotaState() throws Exception {
    exec("delete from dataset_export_usage");
    exec("delete from tenant_quotas");
    exec("delete from audit_logs");
    exec("delete from platform_export_settings_history");
    exec(
        "update platform_export_settings set daily_default_rows=1000000, version=1,"
            + " updated_by='qg4-reset', updated_at=CURRENT_TIMESTAMP where id=1");
  }

  // ------------------------------------------------------------------ 1. 双进程共享默认额度

  @Test
  void twoProcessesShareOneDefaultAndCannotExceedIt() throws Exception {
    seedSettings(100);

    String first;
    String second;
    try (Worker a = Worker.start("reserve-barrier", Map.of("QG4_ROWS", "80"));
        Worker b = Worker.start("reserve-barrier", Map.of("QG4_ROWS", "80"))) {
      a.await("READY");
      b.await("READY");
      a.send("GO");
      b.send("GO");
      first = a.await("RESULT");
      second = b.await("RESULT");
    }

    List<String> results = List.of(first, second);
    assertThat(results).filteredOn(line -> line.equals("RESULT OK")).hasSize(1);
    assertThat(results)
        .filteredOn(line -> line.startsWith("RESULT ERROR"))
        .singleElement()
        .asString()
        .contains("今日企业导出额度已用完");
    assertThat(usage()).isEqualTo(80L);
    assertThat(usageRows()).isEqualTo(1);
  }

  @Test
  void legacyReserveWithoutTheTenantLockDoubleSpendsAcrossProcesses() throws Exception {
    seedSettings(100);
    setUsage(0);

    String first;
    String second;
    try (Worker a = Worker.start("legacy-reserve-barrier", Map.of("QG4_ROWS", "80"));
        Worker b = Worker.start("legacy-reserve-barrier", Map.of("QG4_ROWS", "80"))) {
      a.await("READY");
      b.await("READY");
      a.send("GO");
      b.send("GO");
      // 无锁形态下两次读取都落在同一旧快照区间（0 或已被对方提交的 80），随后各自无条件加 80。
      String firstRead = a.await("LEGACY ");
      String secondRead = b.await("LEGACY ");
      assertThat(List.of(firstRead, secondRead))
          .allSatisfy(line -> assertThat(line).matches("LEGACY used=(0|80)"));
      first = a.await("RESULT");
      second = b.await("RESULT");
    }

    assertThat(first).isEqualTo("RESULT OK");
    assertThat(second).isEqualTo("RESULT OK");
    // 反例成立：无锁形态下两个进程都从 0 出发，写出 160。
    assertThat(usage()).isEqualTo(160L);
  }

  // ---------------------------------------------------- 2. 改额与在途 reserve 的跨进程锁序

  @Test
  void setQuotaWaitsForAnInFlightReserveAcrossProcesses() throws Exception {
    seedSettings(2_000);
    seedQuota(2_000, true);
    setUsage(800);

    String locked;
    LockWait observed;
    String setQuotaResult;
    try (Worker reserving = Worker.start("hold-tenant-lock-then-reserve", Map.of("QG4_ROWS", "500"));
        Worker admin = Worker.start("set-quota-barrier", Map.of("QG4_LIMIT", "900"))) {
      locked = reserving.await("LOCKED ");
      long reservingConnection = Long.parseLong(locked.substring("LOCKED ".length()).trim());
      admin.await("READY");

      // 可控红灯反例：等待方尚未进入数据库时，锁视图对持锁方必须为空。旧实现
      // （select sleep + events_waits_current）此后只能睡满整个预算再失败：select sleep
      // 不取任何行锁，不会被另一会话的 FOR UPDATE 唤醒；events_waits_current 消费者在
      // MySQL 8.4 默认关闭，翻转分支永不触发，因此它只有一次观察机会。
      assertThat(
              lockWaitsFor(
                  reservingConnection,
                  ObservationBudget.startingNow(System::nanoTime, Duration.ofSeconds(10))))
          .as("等待方进入数据库前，锁视图必须为空（可控首次未命中）")
          .isEmpty();

      // LOCKING 由真实改额事务在同一连接上发出：它是随后生产 FOR UPDATE 使用的连接身份。
      // WaiterStarter 只携带这两个进程事件，不携带任何“已入队”断言——入队只能由锁视图证明；
      // 它接收同一个观察预算，进程事件等待不能突破 deadline。
      WaiterStarter starter =
          budget -> {
            budget.requireRemaining("发送 GO 前");
            admin.send("GO");
            admin.await("SUBMITTED", budget);
            return Long.parseLong(
                admin.await("LOCKING ", budget).substring("LOCKING ".length()).trim());
          };

      // 事件链：进程事件 SUBMITTED+LOCKING → 观察器在同一 deadline 内短查询（身份+表+SQL 匹配），
      // 未命中则以 50–200ms 有界退避重查。命中只能来自锁视图行；A 只在观测到 A→B 后才放行。
      observed =
          awaitLockWait(reservingConnection, "tenants", Duration.ofSeconds(30), starter);
      // 锁等待已由数据库证明，现在才允许持锁方提交。
      reserving.send("RELEASE");
      assertThat(reserving.await("COMMITTED")).isEqualTo("COMMITTED");
      setQuotaResult = admin.await("RESULT");
    }

    System.out.println(
        "[qg4-lock-wait] tenants blocking="
            + observed.blockingConnection()
            + " waiting="
            + observed.waitingConnection()
            + " waiting_sql="
            + observed.waitingSql());
    assertThat(observed.waitingSql().toLowerCase()).contains("for update").contains("tenants");
    assertThat(setQuotaResult)
        .startsWith("RESULT ERROR")
        .contains("below current usage");
    assertThat(usage()).isEqualTo(1_300L);
    assertThat(limit()).isEqualTo(2_000L);
  }

  /**
   * 可控反例（QG-4 R5）：B 在 SUBMITTED/LOCKING 之后、发出生产 SQL 之前被事件屏障暂停。
   *
   * <p>先把一个负例专用的真实 waiter W 排进同一行锁队列，取得<b>非空</b>的 A→W 快照；同一快照
   * 既要被“真实 waiter = B”的身份谓词拒绝，也要能被“真实 waiter = W”命中——这同时排除“空集
   * 也会绿”和“谓词拒绝一切”两种不可判别情形。
   *
   * <p>放行 B 的动作交给观察函数自己的 {@link ObservationHook}：首次读取（B 仍在屏障内）必须是
   * 非空 A→W 且未命中，读取返回后才 {@code unhold}；之后的读取必须命中同一 connB。首次 miss →
   * 放行 → 后续 hit 的次序因此来自实际观察函数，而不是函数外的空集或最终绿灯。
   */
  @Test
  void setQuotaWaitIsRejectedWhileTheRealWaiterIsHeldBeforeItsSql() throws Exception {
    seedSettings(2_000);
    seedQuota(2_000, true);
    setUsage(800);

    String locked;
    LockWait observed;
    String setQuotaResult;
    try (Worker reserving = Worker.start("hold-tenant-lock-then-reserve", Map.of("QG4_ROWS", "500"));
        Worker admin = Worker.start("set-quota-hold", Map.of("QG4_LIMIT", "900"))) {
      locked = reserving.await("LOCKED ");
      long reservingConnection = Long.parseLong(locked.substring("LOCKED ".length()).trim());
      admin.await("READY");

      // 屏障内开启改额事务并取得 B 的真实连接身份；B 的下一条语句仍是等待中的 unhold。
      admin.send("GO");
      admin.await("SUBMITTED");
      long waitingConnection =
          Long.parseLong(admin.await("LOCKING ").substring("LOCKING ".length()).trim());

      // 负例专用 W：真实连接、真实 FOR UPDATE，排在 A 之后等待；只用于制造非空 A→W 视图。
      ObservationBudget witnessBudget =
          ObservationBudget.startingNow(System::nanoTime, Duration.ofSeconds(30));
      RowLockWitness negativeWaiter = RowLockWitness.start(tenantId, 30, witnessBudget);
      long negativeWaiterConnection = negativeWaiter.connectionId();
      List<String> events = new ArrayList<>();
      try {
        List<LockWait> activeSnapshot =
            awaitWaitRow(
                reservingConnection, negativeWaiterConnection, negativeWaiter, witnessBudget);
        assertThat(negativeWaiter.threadAlive()).as("快照时 W 必须仍然活跃").isTrue();
        assertThat(activeSnapshot).as("同一视图快照必须非空").isNotEmpty();
        assertThat(activeSnapshot)
            .as("快照里必须确有 A→W")
            .anyMatch(wait -> wait.waitingConnection() == negativeWaiterConnection);
        assertThat(activeSnapshot)
            .as("B 仍在屏障内，快照里不得出现 A→B")
            .noneMatch(wait -> wait.waitingConnection() == waitingConnection);
        // 同一非空快照送真实谓词：对 B 必须拒绝，对 W 必须命中。
        assertThat(
                matchRealWaiter(activeSnapshot, "tenants", waitingConnection, new ArrayList<>()))
            .as("活跃 W 的非空快照不得被误当成真实 waiter B")
            .isNull();
        assertThat(
                matchRealWaiter(
                    activeSnapshot, "tenants", negativeWaiterConnection, new ArrayList<>()))
            .as("同一快照对 W 必须命中，排除“谓词拒绝一切”")
            .isNotNull();
        System.out.println(
            "[qg4-lock-wait-hold] active_snapshot rows="
                + activeSnapshot.size()
                + " witness="
                + negativeWaiterConnection
                + " real_waiter="
                + waitingConnection
                + " b_present=false");

        ObservationHook hook =
            (attempt, waits, match) -> {
              if (attempt == 1) {
                assertThat(match).as("B 在屏障解除前不得被观测为真实等待者").isNull();
                assertThat(waits).as("观察函数首次读取必须是非空 A→W 快照").isNotEmpty();
                assertThat(waits)
                    .anyMatch(wait -> wait.waitingConnection() == negativeWaiterConnection);
                assertThat(waits)
                    .noneMatch(wait -> wait.waitingConnection() == waitingConnection);
                events.add("first_read_miss");
                System.out.println(
                    "[qg4-lock-wait-hold] first_read miss rows="
                        + waits.size()
                        + " real_waiter_absent=true");
                admin.send("unhold");
                events.add("barrier_released");
                System.out.println("[qg4-lock-wait-hold] barrier_released after_first_read");
                return;
              }
              if (match != null) {
                assertThat(match.waitingConnection()).isEqualTo(waitingConnection);
                events.add("subsequent_hit");
                System.out.println(
                    "[qg4-lock-wait-hold] subsequent_read hit waiting="
                        + match.waitingConnection());
              }
            };

        observed =
            awaitLockWait(
                reservingConnection,
                "tenants",
                Duration.ofSeconds(30),
                budget -> waitingConnection,
                hook,
                ObservationEnv.standard());
      } finally {
        // 清理专用 W（独立短上限）；W 退出后才允许释放 A。
        negativeWaiter.close();
      }

      assertThat(events).containsExactly("first_read_miss", "barrier_released", "subsequent_hit");
      reserving.send("RELEASE");
      assertThat(reserving.await("COMMITTED")).isEqualTo("COMMITTED");
      setQuotaResult = admin.await("RESULT");
    }

    System.out.println(
        "[qg4-lock-wait-hold] tenants blocking="
            + observed.blockingConnection()
            + " waiting="
            + observed.waitingConnection()
            + " waiting_sql="
            + observed.waitingSql());
    assertThat(observed.blockingConnection())
        .isEqualTo(Long.parseLong(locked.substring("LOCKED ".length()).trim()));
    assertThat(observed.waitingSql().toLowerCase()).contains("for update").contains("tenants");
    assertThat(setQuotaResult)
        .startsWith("RESULT ERROR")
        .contains("below current usage");
    assertThat(usage()).isEqualTo(1_300L);
    assertThat(limit()).isEqualTo(2_000L);
  }

  // -------------------------------------------------------------- 3. 先提交的设置写决定下一次

  @Test
  void settingsWriteCommitsBeforeReserveAcrossProcesses() throws Exception {
    seedSettings(1_000);

    try (Worker admin = Worker.start("settings-update", Map.of("QG4_ROWS", "50"))) {
      admin.await("READY");
      assertThat(admin.await("RESULT")).isEqualTo("RESULT OK");
    }

    try (Worker reserving = Worker.start("reserve", Map.of("QG4_ROWS", "60"))) {
      reserving.await("READY");
      assertThat(reserving.await("RESULT"))
          .startsWith("RESULT ERROR")
          .contains("今日企业导出额度已用完");
    }

    assertThat(settingsDefaultRows()).isEqualTo(50L);
    assertThat(settingsVersion()).isEqualTo(2L);
    assertThat(settingHistoryRows()).isEqualTo(1);
    assertThat(usageRows()).isZero();
  }

  // ------------------------------------------------------- 4. 显示副本不参与跨进程裁决

  @Test
  void staleDisplayCopyDoesNotDecideReserveAcrossProcesses() throws Exception {
    seedSettings(1_000);
    seedQuota(1_000, true);
    setUsage(60);
    exec("update tenant_quotas set used_value=0 where tenant_id=? and quota_key=?", tenantId, KEY);

    try (Worker reserving = Worker.start("reserve", Map.of("QG4_ROWS", "950"))) {
      reserving.await("READY");
      assertThat(reserving.await("RESULT"))
          .startsWith("RESULT ERROR")
          .contains("今日企业导出额度已用完");
    }

    assertThat(usage()).isEqualTo(60L);
    assertThat(displayUsed()).isZero();
  }

  // ------------------------------------------------ 5. test-only 旧改额形态构造双旧快照

  @Test
  void legacySetQuotaBodyReproducesTheDoubleOldSnapshotAcrossProcesses() throws Exception {
    seedSettings(2_000);
    seedQuota(2_000, true);
    setUsage(800);

    try (Worker legacy = Worker.start("legacy-set-quota-read-barrier", Map.of("QG4_LIMIT", "900"));
        Worker reserving = Worker.start("reserve-barrier", Map.of("QG4_ROWS", "500"))) {
      assertThat(legacy.await("READ ")).contains("limit=2000").contains("used=800");
      reserving.await("READY");
      reserving.send("GO");
      assertThat(reserving.await("RESULT")).isEqualTo("RESULT OK");

      legacy.send("RELEASE");
      assertThat(legacy.await("COMMITTED")).isEqualTo("COMMITTED");
    }

    // 旧形态允许把额度写到低于已提交用量：900 < 1300。当前 M7 用例证明生产路径拒绝该写入。
    assertThat(limit()).isEqualTo(900L);
    assertThat(usage()).isEqualTo(1_300L);
    assertThat(limit()).isLessThan(usage());
  }

  // -------------------------------------------------------------------------- worker 进程

  private static final class Worker implements AutoCloseable {
    private final String scenario;
    private final Process process;
    private final Path logFile;
    private final BufferedWriter stdin;
    private final BlockingQueue<String> lines = new LinkedBlockingQueue<>();
    private final List<String> observed = new ArrayList<>();
    private final Thread pump;

    private Worker(String scenario, Process process, Path logFile) {
      this.scenario = scenario;
      this.process = process;
      this.logFile = logFile;
      this.stdin =
          new BufferedWriter(new OutputStreamWriter(process.getOutputStream(), StandardCharsets.UTF_8));
      this.pump = new Thread(this::pump, "qg4-worker-" + scenario);
      this.pump.setDaemon(true);
      this.pump.start();
    }

    static Worker start(String scenario, Map<String, String> extra) throws IOException {
      Map<String, String> environment = new HashMap<>();
      environment.put("QG4_SCENARIO", scenario);
      environment.put("QG4_TENANT", Long.toString(tenantId));
      environment.put("QG4_DAY", Instant.now().toString().substring(0, 10));
      // 连接信息与运行开关经 SPRING_APPLICATION_JSON 注入：优先级高于 application*.yml，
      // 且密码不出现在子进程 argv 中。
      environment.put("SPRING_APPLICATION_JSON", workerConfigurationJson());
      environment.putAll(extra);

      ProcessBuilder builder =
          new ProcessBuilder(
              javaExecutable(),
              "-Xms64m",
              "-Xmx512m",
              "-XX:ActiveProcessorCount=2",
              "-XX:ErrorFile=" + workerLogDir.resolve("hs_err_pid%p.log"),
              "-cp",
              workerClasspath,
              "-Dfile.encoding=UTF-8",
              QuotaWorkerMain.class.getName());
      builder.environment().putAll(environment);
      builder.redirectErrorStream(true);
      builder.directory(Path.of("").toAbsolutePath().toFile());
      Process process = builder.start();
      return new Worker(
          scenario, process, workerLogDir.resolve(scenario + "-" + process.pid() + ".log"));
    }

    /** 单线程同时做协议分发与原始输出落盘，避免两个消费者争抢同一行流。 */
    private void pump() {
      try (BufferedReader reader =
              new BufferedReader(
                  new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8));
          BufferedWriter log =
              Files.newBufferedWriter(
                  logFile,
                  StandardCharsets.UTF_8,
                  java.nio.file.StandardOpenOption.CREATE,
                  java.nio.file.StandardOpenOption.APPEND)) {
        String line;
        while ((line = reader.readLine()) != null) {
          log.write(line);
          log.newLine();
          log.flush();
          lines.put(line);
        }
      } catch (Exception ignored) {
        // 进程结束时流关闭属正常
      } finally {
        lines.offer("__EXIT__");
      }
    }

    String await(String prefix) throws InterruptedException {
      return await(
          prefix,
          ObservationBudget.startingNow(System::nanoTime, Duration.ofSeconds(WAIT_SECONDS)));
    }

    /** 进程事件等待与观察共享同一 deadline：每次轮询前检查剩余预算，耗尽即失败关闭。 */
    String await(String prefix, ObservationBudget budget) throws InterruptedException {
      while (true) {
        if (budget.remainingNanos() <= 0) {
          throw new ObservationBudgetExhausted(
              "等待 worker " + scenario + " 的 " + prefix + " 超出观察预算；输出：" + tail());
        }
        long pollMillis = Math.max(1, Math.min(200, budget.remainingMillis()));
        String line = lines.poll(pollMillis, TimeUnit.MILLISECONDS);
        if (line == null) continue;
        if ("__EXIT__".equals(line)) {
          lines.offer("__EXIT__");
          throw new AssertionError(
              "worker " + scenario + " 在出现 " + prefix + " 前退出；输出：" + tail());
        }
        if (line.startsWith(prefix)) return line;
        synchronized (observed) {
          if (observed.size() < 400) observed.add(line);
        }
      }
    }

    void send(String command) throws IOException {
      stdin.write(command);
      stdin.newLine();
      stdin.flush();
    }

    private String tail() {
      synchronized (observed) {
        return String.join(" | ", observed.subList(Math.max(0, observed.size() - 30), observed.size()));
      }
    }

    @Override
    public void close() {
      try {
        if (process.isAlive()) {
          stdin.write("RELEASE");
          stdin.newLine();
          stdin.write("QUIT");
          stdin.newLine();
          stdin.flush();
        }
      } catch (IOException ignored) {
        // 进程可能已退出
      }
      try {
        if (!process.waitFor(30, TimeUnit.SECONDS)) process.destroyForcibly();
      } catch (InterruptedException interrupted) {
        Thread.currentThread().interrupt();
      } finally {
        pump.interrupt();
        try {
          stdin.close();
        } catch (IOException ignored) {
          // 忽略关闭异常
        }
      }
    }
  }

  // ------------------------------------------------------------------------------ 锁视图

  record LockWait(
      long blockingConnection,
      long waitingConnection,
      String objectName,
      String lockType,
      String lockMode,
      String waitingSql) {}

  /**
   * 观察预算：进程启动事件、连接建立、查询、后续重查与接受命中前检查共用同一个 deadline。
   * 只用于测试观察器，不改变任何生产契约。
   */
  static final class ObservationBudget {
    /** JDBC 的 connect/socket/query 超时是整数秒，按剩余预算向上取整；粒度余量最多约 1 秒。 */
    private static final int JDBC_TIMEOUT_CAP_SECONDS = 300;

    private final NanoClock clock;
    private final long deadlineNanos;

    private ObservationBudget(NanoClock clock, long deadlineNanos) {
      this.clock = clock;
      this.deadlineNanos = deadlineNanos;
    }

    static ObservationBudget startingNow(NanoClock clock, Duration total) {
      return new ObservationBudget(clock, clock.nanoTime() + total.toNanos());
    }

    long remainingNanos() {
      return deadlineNanos - clock.nanoTime();
    }

    long remainingMillis() {
      return Math.max(0, remainingNanos() / 1_000_000L);
    }

    /** 每次阻塞与接受命中前调用；耗尽即失败关闭，不接受任何“晚到的成功”。 */
    void requireRemaining(String stage) {
      if (remainingNanos() <= 0) {
        throw new ObservationBudgetExhausted("观察预算已耗尽（" + stage + "）");
      }
    }

    int jdbcSeconds() {
      long millis = remainingMillis();
      return (int) Math.max(1, Math.min(JDBC_TIMEOUT_CAP_SECONDS, (millis + 999) / 1000));
    }
  }

  /** 观察预算耗尽：失败关闭，不返回任何命中。 */
  static final class ObservationBudgetExhausted extends AssertionError {
    ObservationBudgetExhausted(String message) {
      super(message);
    }
  }

  /** 单调时钟（方法级测试注入受控实现，避免真实等待 30 秒）。 */
  @FunctionalInterface
  interface NanoClock {
    long nanoTime();
  }

  /** 退避实现（方法级测试注入“推进受控时钟”的实现，不产生真实睡眠）。 */
  @FunctionalInterface
  interface Sleeper {
    void sleep(long millis) throws InterruptedException;
  }

  /** 锁视图读取：一次观察只建立一条专用连接。 */
  interface LockView {
    LockViewSession open(ObservationBudget budget) throws SQLException;
  }

  interface LockViewSession extends AutoCloseable {
    List<LockWait> read(long blockingConnection, ObservationBudget budget) throws SQLException;

    @Override
    void close();
  }

  /** 观察函数的读取钩子：在每次读取返回后、下一次读取之前执行（用于放行外部屏障）。 */
  @FunctionalInterface
  interface ObservationHook {
    ObservationHook NONE = (attempt, waits, match) -> {};

    void after(int attempt, List<LockWait> waits, LockWait match) throws Exception;
  }

  /** 观察环境：真实 MySQL 锁视图、单调时钟、退避实现；方法级测试替换后三者。 */
  record ObservationEnv(LockView view, NanoClock clock, Sleeper sleeper) {
    static ObservationEnv standard() {
      return new ObservationEnv(
          QuotaCrossProcessMysqlTest::openObservationView, System::nanoTime, Thread::sleep);
    }
  }

  /** 启动真实等待方并返回其数据库连接身份；身份来自真实改额事务本身，不是任何辅助连接。 */
  @FunctionalInterface
  interface WaiterStarter {
    long start(ObservationBudget budget) throws Exception;
  }

  /**
   * 跨进程锁等待观察（QG-4 R5）：成功只由一条同时满足四个条件的锁视图记录证明——blocker 是
   * 原始持锁方 A、waiter 是真实改额 worker B 的连接（{@code waitingConnection}）、目标表、实际
   * {@code FOR UPDATE} SQL。任何辅助连接都不能充当 B。
   *
   * <p>预算纪律：{@code starter.start()} 的进程事件等待、观察连接建立、每次查询、每次重查前的
   * 退避、以及接受命中前，全部检查同一个 {@link ObservationBudget}；底层 connect/socket/query
   * 超时按剩余预算设置（整数秒向上取整，余量 ≤1s 且明确记录）。预算耗尽、SQL 失败、中断一律
   * 失败关闭，不接受“晚到的成功”，并保留首因与已观察摘要。
   *
   * <p>等待方式：首次读取未命中后，测试观察器以 50–200ms 有界退避在同一 deadline 内重查锁视图。
   * 退避只节流，**不是锁证据**；证据只来自锁视图行。调用链没有空转忙等、没有
   * {@code select sleep}、没有 KILL，也不释放持锁方——A 只在调用方拿到命中后才放行。
   */
  private static LockWait awaitLockWait(
      long blockingConnection, String objectName, Duration timeout, WaiterStarter starter)
      throws Exception {
    return awaitLockWait(
        blockingConnection,
        objectName,
        timeout,
        starter,
        ObservationHook.NONE,
        ObservationEnv.standard());
  }

  static LockWait awaitLockWait(
      long blockingConnection,
      String objectName,
      Duration timeout,
      WaiterStarter starter,
      ObservationHook hook,
      ObservationEnv env)
      throws Exception {
    ObservationBudget budget = ObservationBudget.startingNow(env.clock(), timeout);
    List<String> seen = new ArrayList<>();
    List<String> reads = new ArrayList<>();

    // 进程事件：真实等待方开启改额事务并交出连接身份；此后每一次观察都按该身份匹配。
    long waitingConnection;
    try {
      waitingConnection = starter.start(budget);
    } catch (ObservationBudgetExhausted exhausted) {
      throw new ObservationBudgetExhausted(
          exhausted.getMessage() + "；进程事件阶段未进入锁视图观察；已观察到的等待：" + seen);
    }

    LockViewSession session = null;
    try {
      budget.requireRemaining("建立锁视图观察连接前");
      session = env.view().open(budget);
      for (int attempt = 1; ; attempt++) {
        budget.requireRemaining("读取锁视图前（第 " + attempt + " 次）");
        long readStarted = env.clock().nanoTime();
        List<LockWait> waits = session.read(blockingConnection, budget);
        long readMillis = Math.max(0, (env.clock().nanoTime() - readStarted) / 1_000_000L);
        LockWait hit = matchRealWaiter(waits, objectName, waitingConnection, seen);
        reads.add(
            "read#"
                + attempt
                + " rows="
                + waits.size()
                + " matched="
                + (hit != null)
                + " elapsed="
                + readMillis
                + "ms");
        if (hit != null) {
          // 命中也要在预算内才算数：晚到的成功一律拒绝。
          budget.requireRemaining("接受锁视图命中前（第 " + attempt + " 次）");
        }
        // 钩子先于命中返回执行：外部屏障只能在“首次读取已发生”之后放行。
        hook.after(attempt, waits, hit);
        if (hit != null) return hit;
        if (budget.remainingNanos() <= 0) break;
        long backoffMillis =
            Math.min(
                budget.remainingMillis(),
                Math.min(
                    OBSERVATION_BACKOFF_MAX_MILLIS, OBSERVATION_BACKOFF_FIRST_MILLIS * attempt));
        if (backoffMillis > 0) env.sleeper().sleep(backoffMillis);
      }
    } finally {
      if (session != null) session.close();
    }
    throw new ObservationBudgetExhausted(
        "未在观察预算内观察到真实改额等待（blocking="
            + blockingConnection
            + "，waiting="
            + waitingConnection
            + "，表="
            + objectName
            + "）；读取："
            + reads
            + "；已观察到的等待："
            + seen);
  }

  /**
   * 只返回同时满足「waiter 是真实改额连接 + 目标表 + 实际 FOR UPDATE SQL」的那条等待，
   * 同时记录所有观察到的等待供失败诊断。辅助见证连接的身份与真实 waiter 不同，结构上
   * 不可能被误当作 B。
   */
  static LockWait matchRealWaiter(
      List<LockWait> waits, String objectName, long waitingConnection, List<String> seen) {
    LockWait match = null;
    for (LockWait wait : waits) {
      seen.add(wait.toString());
      String sql = wait.waitingSql() == null ? "" : wait.waitingSql().toLowerCase();
      if (match == null
          && wait.waitingConnection() == waitingConnection
          && wait.objectName().equalsIgnoreCase(objectName)
          && sql.contains("for update")) {
        match = wait;
      }
    }
    return match;
  }

  /**
   * 专用观察会话：一条独立连接承载本轮全部短查询（不与 worker/见证连接复用，也不被 KILL）。
   * connect/socket 超时按剩余预算设置，语句另设 query timeout；退出时关闭连接。
   */
  private static LockViewSession openObservationView(ObservationBudget budget) throws SQLException {
    Connection connection = open(budget);
    return new LockViewSession() {
      @Override
      public List<LockWait> read(long blockingConnection, ObservationBudget readBudget)
          throws SQLException {
        readBudget.requireRemaining("查询锁视图前");
        try (PreparedStatement statement = connection.prepareStatement(LOCK_WAIT_SQL)) {
          statement.setQueryTimeout(readBudget.jdbcSeconds());
          statement.setLong(1, blockingConnection);
          try (ResultSet rows = statement.executeQuery()) {
            return readLockWaits(rows);
          }
        }
      }

      @Override
      public void close() {
        closeQuietly(connection);
      }
    };
  }

  /** 一次预算内的锁视图快照（连接随即关闭），用于用例自身的观察步骤。 */
  private static List<LockWait> lockWaitsFor(long blockingConnection, ObservationBudget budget)
      throws SQLException {
    try (LockViewSession session = openObservationView(budget)) {
      return session.read(blockingConnection, budget);
    }
  }

  /**
   * 负例见证进入锁视图的等待：在同一预算内以 50ms 有界退避轮询，直到出现 A→W 的真实等待行；
   * 返回的就是那一份非空快照。W 已失败或预算耗尽即失败关闭，保留 W 的终态与首因。
   */
  private static List<LockWait> awaitWaitRow(
      long blockingConnection,
      long waitingConnection,
      RowLockWitness waiter,
      ObservationBudget budget)
      throws Exception {
    List<String> reads = new ArrayList<>();
    while (true) {
      budget.requireRemaining("等待负例见证进入锁视图前");
      List<LockWait> waits = lockWaitsFor(blockingConnection, budget);
      boolean present =
          waits.stream()
              .anyMatch(
                  wait ->
                      wait.waitingConnection() == waitingConnection
                          && wait.objectName().equalsIgnoreCase("tenants"));
      reads.add("rows=" + waits.size() + " witness_present=" + present);
      if (present) {
        budget.requireRemaining("接受负例见证快照前");
        return waits;
      }
      if (budget.remainingNanos() <= 0) break;
      long backoff = Math.min(budget.remainingMillis(), OBSERVATION_BACKOFF_FIRST_MILLIS);
      if (backoff > 0) Thread.sleep(backoff);
    }
    throw new ObservationBudgetExhausted(
        "负例见证未进入 tenants 锁视图（blocking="
            + blockingConnection
            + "，witness="
            + waitingConnection
            + "，状态="
            + waiter.describe()
            + "）；读取："
            + reads);
  }

  /**
   * 行锁见证：以 {@code select ... for update} 加入目标行锁队列。QG-4 R5 后它只作为负例专用 W
   * 保留（制造非空 A→W 视图），不再参与正例计时：没有起搏、没有传输重试。
   *
   * <p>失败关闭纪律：执行结果只以终态枚举返回，SQL 异常不再被吞；超时、中断、启动失败全部抛错
   * 而非正常返回；连接/语句超时与启动等待都来自同一观察预算；任何路径退出都 abort+close 连接、
   * join 线程（清理上限单列），不复用、不 KILL。
   */
  static final class RowLockWitness {
    /** 见证语句的终态：grant（拿到行锁）、服务端锁等待超时、SQL 执行失败、语句尚未发出。 */
    enum Outcome {
      GRANTED,
      LOCK_WAIT_TIMEOUT,
      SQL_FAILURE,
      NOT_SUBMITTED
    }

    /** 见证线程超过剩余 deadline 仍未结束：机制失效，调用方失败关闭并保留首因。 */
    static final class WitnessTimeoutFailure extends Exception {
      WitnessTimeoutFailure(String message) {
        super(message);
      }
    }

    private final Connection connection;
    private final long connectionId;
    private final Thread thread;
    private final CountDownLatch submitted = new CountDownLatch(1);
    private final Object stateLock = new Object();
    private volatile boolean done;
    private volatile Outcome outcome = Outcome.NOT_SUBMITTED;
    private volatile SQLException firstFailure;

    RowLockWitness(Connection connection, long connectionId, long tenant) {
      this.connection = connection;
      this.connectionId = connectionId;
      this.thread =
          new Thread(
              () -> {
                try (PreparedStatement statement =
                    connection.prepareStatement("select id from tenants where id=? for update")) {
                  statement.setLong(1, tenant);
                  submitted.countDown();
                  try (ResultSet ignored = statement.executeQuery()) {
                    finish(Outcome.GRANTED, null);
                  }
                } catch (SQLException error) {
                  finish(
                      isLockWaitTimeout(error) ? Outcome.LOCK_WAIT_TIMEOUT : Outcome.SQL_FAILURE,
                      error);
                } finally {
                  // 语句尚未发出（连接/线程故障）时也要解除启动等待，且终态不为成功。
                  submitted.countDown();
                  finishIfAbsent(Outcome.NOT_SUBMITTED, null);
                }
              },
              "qg4-lock-witness");
      this.thread.setDaemon(true);
    }

    /**
     * 启动见证：连接/语句超时与启动等待都来自同一观察预算（整数秒向上取整，允许 ≤1s 粒度余量）。
     * 任何失败都关闭连接并失败关闭，保留 connId/outcome/errorCode/sqlState 与首因；不做传输重试，
     * 也不把 08S01 推断成“SQL 未到服务端”。
     *
     * <p>所有权：成功返回前连接与线程由工厂拥有；任一步失败都由 {@code finally} 统一
     * abort/close/join，成功返回后所有权才交给调用方的 try/finally。初始化后、启动线程前先检查
     * 一次预算，避免在已过期时创建线程；该检查不替代启动后的失败清理。
     */
    static RowLockWitness start(long tenant, int timeoutSeconds, ObservationBudget budget)
        throws SQLException {
      return start(tenant, timeoutSeconds, budget, () -> {});
    }

    /**
     * 测试专用重载：{@code afterThreadStarted} 在线程 start 之后、启动后预算检查之前执行，用于
     * 确定性地覆盖“线程已启动但尚未交付句柄”的失败窗口。生产调用者使用三参数重载。
     */
    static RowLockWitness start(
        long tenant, int timeoutSeconds, ObservationBudget budget, Runnable afterThreadStarted)
        throws SQLException {
      budget.requireRemaining("启动行锁见证前");
      Connection connection = open(budget);
      long connectionId = -1;
      RowLockWitness witness = null;
      boolean handedOff = false;
      try {
        // 行锁必须在显式事务里取得：autocommit 下 for update 会立刻释放，观察不到任何等待。
        connection.setAutoCommit(false);
        int serverSeconds =
            (int) Math.max(1, Math.min(timeoutSeconds, (long) budget.jdbcSeconds()));
        try (Statement statement = connection.createStatement()) {
          statement.execute("set innodb_lock_wait_timeout=" + serverSeconds);
          statement.setQueryTimeout(budget.jdbcSeconds());
          try (ResultSet rows = statement.executeQuery("select connection_id()")) {
            rows.next();
            connectionId = rows.getLong(1);
          }
        }
        // 连接初始化可能已经耗尽预算：不要在过期后启动线程；启动后的失败仍由 finally 清理。
        budget.requireRemaining("启动见证线程前");
        witness = new RowLockWitness(connection, connectionId, tenant);
        witness.thread.start();
        afterThreadStarted.run();
        budget.requireRemaining("等待见证语句发出前");
        try {
          if (!witness.submitted.await(budget.remainingMillis(), TimeUnit.MILLISECONDS)) {
            throw new SQLException("行锁见证语句未在剩余观察预算内发出（conn=" + connectionId + "）");
          }
        } catch (InterruptedException interrupted) {
          Thread.currentThread().interrupt();
          throw new SQLException("等待行锁见证启动被中断（conn=" + connectionId + "）", interrupted);
        }
        // 消除 countDown 与 finish 之间的读竞态：只有线程已退出（语句立刻失败）才把
        // NOT_SUBMITTED/SQL_FAILURE 视为启动失败；仍在执行的语句属正常等待路径。
        if (!witness.thread.isAlive()) {
          try {
            witness.thread.join(Math.max(1, Math.min(1_000L, budget.remainingMillis())));
          } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new SQLException("等待行锁见证终态被中断（conn=" + connectionId + "）", interrupted);
          }
        }
        boolean startFailed =
            !witness.thread.isAlive()
                && (witness.outcome == Outcome.SQL_FAILURE
                    || witness.outcome == Outcome.NOT_SUBMITTED);
        if (startFailed) {
          SQLException first = witness.firstFailure;
          throw new SQLException(
              "行锁见证语句未能发出（conn="
                  + connectionId
                  + "，outcome="
                  + witness.outcome
                  + "，errorCode="
                  + (first == null ? "n/a" : first.getErrorCode())
                  + "，sqlState="
                  + (first == null ? "n/a" : first.getSQLState())
                  + "）："
                  + (first == null ? "无首因" : String.valueOf(first.getMessage())),
              first);
        }
        handedOff = true;
        return witness;
      } finally {
        if (!handedOff) {
          cleanupFailedStart(witness, connection);
        }
      }
    }

    /**
     * 启动失败回收：成功交付前工厂始终拥有资源。清理期间临时清除中断标记，确保 abort/close/join
     * 真正执行；清理结束恢复调用方中断语义。清理异常不得覆盖启动首因（close() 已对常规 JDBC
     * 异常兜底，这里再兜一层 RuntimeException）。
     */
    private static void cleanupFailedStart(RowLockWitness witness, Connection connection) {
      boolean interrupted = Thread.interrupted();
      try {
        if (witness != null) {
          witness.close();
        } else {
          closeQuietly(connection);
        }
      } catch (RuntimeException ignored) {
        // 清理噪声不得替换原始启动异常
      } finally {
        if (interrupted) Thread.currentThread().interrupt();
      }
    }

    long connectionId() {
      return connectionId;
    }

    SQLException firstFailure() {
      return firstFailure;
    }

    boolean threadAlive() {
      return thread.isAlive();
    }

    /** 失败诊断：连接身份、线程存活、终态与首因，不替代任何锁证据。 */
    String describe() {
      SQLException failure = firstFailure;
      return "conn="
          + connectionId
          + " alive="
          + thread.isAlive()
          + " outcome="
          + outcome
          + (failure == null
              ? ""
              : " cause=" + failure.getClass().getSimpleName() + ": " + failure.getMessage());
    }

    /**
     * 等待终态：显式区分 grant / 服务端超时 / SQL 失败 / 未发出 / 客户端超时 / 中断。
     * 只在剩余 deadline 内有界等待；线程未结束抛 {@link WitnessTimeoutFailure}，不宣称成功。
     */
    Outcome awaitTerminal(long deadlineNanos)
        throws InterruptedException, WitnessTimeoutFailure, SQLException {
      long remainingMillis = Math.max(0, deadlineNanos - System.nanoTime()) / 1_000_000L;
      thread.join(remainingMillis + 1);
      if (Thread.currentThread().isInterrupted()) throw new InterruptedException("等待行锁见证被中断");
      if (thread.isAlive())
        throw new WitnessTimeoutFailure(
            "行锁见证线程未在剩余预算内结束（conn=" + connectionId + "，存活=" + thread.isAlive() + "）");
      if (outcome == Outcome.SQL_FAILURE) {
        throw new SQLException(
            "行锁见证 SQL 失败（conn=" + connectionId + "）：" + firstFailure, firstFailure);
      }
      return outcome;
    }

    void close() {
      try {
        // abort 直接释放底层 socket，不会等待仍在 executeQuery 的见证线程
        connection.abort(Runnable::run);
      } catch (SQLException | RuntimeException ignored) {
        // 驱动不支持 abort 时退回 close
      }
      closeQuietly(connection);
      try {
        thread.join(WITNESS_CLEANUP_MILLIS);
      } catch (InterruptedException interrupted) {
        Thread.currentThread().interrupt();
      }
    }

    private static boolean isLockWaitTimeout(SQLException error) {
      // MySQL error 1205 = ER_LOCK_WAIT_TIMEOUT
      return error.getErrorCode() == 1205;
    }

    private void finish(Outcome terminal, SQLException failure) {
      synchronized (stateLock) {
        if (done) return;
        done = true;
        outcome = terminal;
        if (failure != null && firstFailure == null) firstFailure = failure;
      }
    }

    private void finishIfAbsent(Outcome terminal, SQLException failure) {
      finish(terminal, failure);
    }

    private static void closeQuietly(Connection connection) {
      try {
        connection.close();
      } catch (SQLException | RuntimeException ignored) {
        // 已关闭
      }
    }
  }

  private static List<LockWait> readLockWaits(ResultSet rows) throws SQLException {
    List<LockWait> waits = new ArrayList<>();
    while (rows.next())
      waits.add(
          new LockWait(
              rows.getLong("blocking_conn"),
              rows.getLong("waiting_conn"),
              rows.getString("object_name"),
              rows.getString("lock_type"),
              rows.getString("lock_mode"),
              rows.getString("waiting_sql")));
    return waits;
  }

  // ------------------------------------------------------------------------ SQL 辅助

  private static long insertTenant() throws SQLException {
    try (Connection connection = open();
        PreparedStatement statement =
            connection.prepareStatement(
                "insert into tenants(tenant_key,name,status) values(?,?,'ACTIVE')",
                Statement.RETURN_GENERATED_KEYS)) {
      statement.setString(1, "qg4-" + UUID.randomUUID().toString().substring(0, 8));
      statement.setString(2, "QG-4 cross-process tenant");
      statement.executeUpdate();
      try (ResultSet keys = statement.getGeneratedKeys()) {
        keys.next();
        return keys.getLong(1);
      }
    }
  }

  private static void seedSettings(long dailyDefaultRows) throws SQLException {
    exec(
        "update platform_export_settings set daily_default_rows=?, version=1,"
            + " updated_at=CURRENT_TIMESTAMP, updated_by='qg4-seed' where id=1",
        dailyDefaultRows);
  }

  private static void seedQuota(long limit, boolean enforced) throws SQLException {
    exec(
        "insert into tenant_quotas(tenant_id,quota_key,limit_value,used_value,enforced,updated_at)"
            + " values(?,?,?,0,?,CURRENT_TIMESTAMP)",
        tenantId,
        KEY,
        limit,
        enforced);
  }

  private static void setUsage(long rows) throws SQLException {
    exec(
        "insert into dataset_export_usage(tenant_id,usage_day,used_rows)"
            + " values(?,?,?) on duplicate key update used_rows=values(used_rows)",
        tenantId,
        today(),
        rows);
  }

  private static long usage() throws SQLException {
    return scalar(
        "select used_rows from dataset_export_usage where tenant_id=? and usage_day=?",
        tenantId,
        today());
  }

  private static long usageRows() throws SQLException {
    return scalar("select count(*) from dataset_export_usage where tenant_id=?", tenantId);
  }

  private static long limit() throws SQLException {
    return scalar(
        "select limit_value from tenant_quotas where tenant_id=? and quota_key=?", tenantId, KEY);
  }

  private static long displayUsed() throws SQLException {
    return scalar(
        "select used_value from tenant_quotas where tenant_id=? and quota_key=?", tenantId, KEY);
  }

  private static long settingsDefaultRows() throws SQLException {
    return scalar("select daily_default_rows from platform_export_settings where id=1");
  }

  private static long settingsVersion() throws SQLException {
    return scalar("select version from platform_export_settings where id=1");
  }

  private static long settingHistoryRows() throws SQLException {
    return scalar("select count(*) from platform_export_settings_history");
  }

  private static long scalar(String sql, Object... args) throws SQLException {
    try (Connection connection = open();
        PreparedStatement statement = connection.prepareStatement(sql)) {
      bind(statement, args);
      try (ResultSet rows = statement.executeQuery()) {
        rows.next();
        return rows.getLong(1);
      }
    }
  }

  private static void exec(String sql, Object... args) throws SQLException {
    try (Connection connection = open();
        PreparedStatement statement = connection.prepareStatement(sql)) {
      bind(statement, args);
      statement.executeUpdate();
    }
  }

  private static void bind(PreparedStatement statement, Object... args) throws SQLException {
    for (int index = 0; index < args.length; index++) {
      Object value = args[index];
      if (value instanceof Long number) statement.setLong(index + 1, number);
      else if (value instanceof Integer number) statement.setInt(index + 1, number);
      else if (value instanceof Boolean flag) statement.setBoolean(index + 1, flag);
      else if (value instanceof Timestamp timestamp) statement.setTimestamp(index + 1, timestamp);
      else statement.setString(index + 1, String.valueOf(value));
    }
  }

  private static Connection open() throws SQLException {
    return DriverManager.getConnection(observationUrl(), username, password);
  }

  /** 观察连接：connect/socket 超时按剩余预算设置（整数秒向上取整，粒度余量 ≤1s）。 */
  private static Connection open(ObservationBudget budget) throws SQLException {
    budget.requireRemaining("建立观察连接前");
    return DriverManager.getConnection(
        observationUrl(budget.jdbcSeconds() * 1_000), username, password);
  }

  private static Connection admin() throws SQLException {
    return DriverManager.getConnection(adminUrl, username, password);
  }

  private static String today() {
    return Instant.now().toString().substring(0, 10);
  }

  private static String baseUrl(String jdbcUrl) {
    return jdbcUrl.substring(0, jdbcUrl.indexOf('/', "jdbc:mysql://".length() + 1));
  }

  /**
   * 非观察路径（schema/seed 等）的连接 URL：显式启用 Connector/J 的 TCP keep-alive 与固定的有界
   * socket/connect 超时；这些调用不参与观察预算。
   */
  private static String observationUrl() {
    return observationUrlParams("socketTimeout=90000&connectTimeout=10000");
  }

  /**
   * 观察路径的连接 URL：socket 与 connect 都使用按剩余预算换算的毫秒值，使连接建立与读取受同一
   * deadline 约束。传输参数不改变锁证据语义，服务端语句超时仍由 {@code innodb_lock_wait_timeout}
   * 与 {@code setQueryTimeout} 控制。
   */
  private static String observationUrl(int timeoutMillis) {
    return observationUrlParams(
        "socketTimeout=" + timeoutMillis + "&connectTimeout=" + timeoutMillis);
  }

  private static String observationUrlParams(String timeouts) {
    return schemaUrl
        + (schemaUrl.contains("?") ? "&" : "?")
        + "tcpKeepAlive=true&"
        + timeouts
        + "&maxAllowedPacket=16777216";
  }

  private static void closeQuietly(Connection connection) {
    try {
      connection.close();
    } catch (SQLException | RuntimeException ignored) {
      // 已关闭
    }
  }

  private static String javaExecutable() {
    String executable = System.getProperty("os.name").startsWith("Windows") ? "java.exe" : "java";
    return Path.of(System.getProperty("java.home"), "bin", executable).toString();
  }

  /** worker 的完整外部配置；除连接串外，其余开关都必须显式关闭，避免后台任务干扰竞争窗口。 */
  private static String workerConfigurationJson() throws IOException {
    Map<String, Object> json = new HashMap<>();
    json.put(
        "spring",
        Map.of(
            "datasource",
            Map.of(
                "url", schemaUrl,
                "username", username,
                "password", password,
                "hikari", Map.of("maximum-pool-size", 3)),
            "flyway", Map.of("enabled", false),
            "jpa", Map.of("hibernate", Map.of("ddl-auto", "none")),
            "main", Map.of("banner-mode", "off")));
    json.put("logging", Map.of("level", Map.of("root", "ERROR")));
    json.put("server", Map.of("port", 0));
    json.put(
        "app",
        Map.of(
            "scheduler", Map.of("enabled", false),
            "data-platform", Map.of("worker", Map.of("enabled", false)),
            "bootstrap-admin", Map.of("enabled", false),
            "demo-data", Map.of("enabled", false),
            "platform", Map.of("redis", Map.of("enabled", false)),
            "jwt", Map.of("secret", "qg4-worker-secret-key-at-least-32-bytes-long")));
    json.put("management", Map.of("health", Map.of("redis", Map.of("enabled", false))));
    json.put("mail", Map.of("scheduler", Map.of("fixed-delay-ms", 3_600_000)));
    return JsonMapper.builder().build().writeValueAsString(json);
  }

  /**
   * 本次构建目录：surefire 把测试类放在 {@code <build>/test-classes}，父目录即
   * {@code -Dgm.build.directory} 指向的目录。worker 日志、证据副本都从它派生，
   * 这样每一轮（R1/R2/R3…）天然隔离，不存在跨轮次复用。
   */
  private static Path buildDirectory() {
    try {
      Path testClasses =
          Path.of(
              QuotaCrossProcessMysqlTest.class
                  .getProtectionDomain()
                  .getCodeSource()
                  .getLocation()
                  .toURI());
      Path build = testClasses.getParent();
      if (build == null) throw new IllegalStateException("无法定位构建目录：" + testClasses);
      return build.toAbsolutePath().normalize();
    } catch (URISyntaxException error) {
      throw new IllegalStateException("无法解析测试类位置", error);
    }
  }

  /**
   * surefire 默认用 manifest-only booter jar 启动测试 JVM；直接把它当 {@code -cp} 传给 worker 会
   * 找不到类，所以展开 booter 的 {@code Class-Path} 清单。
   */
  private static String workerClasspath() throws IOException {
    List<String> entries = new ArrayList<>();
    for (String raw : System.getProperty("java.class.path").split(java.util.regex.Pattern.quote(File.pathSeparator)))
      if (!raw.isBlank()) entries.add(raw);
    for (String raw : List.copyOf(entries)) {
      Path path = Path.of(raw);
      if (!Files.isRegularFile(path) || !path.getFileName().toString().startsWith("surefirebooter"))
        continue;
      try (JarFile jar = new JarFile(path.toFile())) {
        String classPath = jar.getManifest().getMainAttributes().getValue(Attributes.Name.CLASS_PATH);
        if (classPath == null) continue;
        for (String url : classPath.trim().split("\\s+"))
          entries.add(new File(URI.create(url)).getAbsolutePath());
      }
    }
    return String.join(File.pathSeparator, entries.stream().distinct().toList());
  }
}
