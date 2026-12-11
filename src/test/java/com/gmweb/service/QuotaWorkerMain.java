package com.gmweb.service;

import com.gmweb.GmWebApplication;
import com.gmweb.security.TenantContext;
import java.io.BufferedReader;
import java.io.FileDescriptor;
import java.io.FileOutputStream;
import java.io.InputStreamReader;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.Objects;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 跨进程额度 worker（QUOTA-GOVERNANCE QG-4 R1）：独立 JVM、独立 Spring 上下文、独立连接池。
 *
 * <p>worker 只做两件事：启动真实生产 bean，然后按父进程给出的场景调用它们。等待与释放都由父进程
 * 的行协议驱动（{@code GO}/{@code RELEASE}），不使用 sleep 或 JVM 内共享状态。协议输出走 stdout，
 * 每行以固定前缀开头（{@code READY}/{@code LOCKED}/{@code RESULT}/{@code READY...}）。
 *
 * <p>数据库连接信息只经环境变量传入，密码从受保护的 secret 文件读取，不写入 argv 或日志。
 */
public final class QuotaWorkerMain {
  private static final String QUOTA_KEY = "export_rows_per_day";

  private QuotaWorkerMain() {}

  public static void main(String[] args) throws Exception {
    Map<String, String> env = System.getenv();
    String scenario = require(env, "QG4_SCENARIO");
    long tenant = Long.parseLong(require(env, "QG4_TENANT"));
    String day = require(env, "QG4_DAY");
    long rows = Long.parseLong(env.getOrDefault("QG4_ROWS", "0"));
    long limit = Long.parseLong(env.getOrDefault("QG4_LIMIT", "0"));
    boolean enforced = Boolean.parseBoolean(env.getOrDefault("QG4_ENFORCED", "true"));

    PrintStream out =
        new PrintStream(new FileOutputStream(FileDescriptor.out), true, StandardCharsets.UTF_8);
    BufferedReader in = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8));

    try (ConfigurableApplicationContext context =
        new SpringApplicationBuilder(GmWebApplication.class)
            .web(WebApplicationType.SERVLET)
            .run()) {
      DailyExportQuota quota = context.getBean(DailyExportQuota.class);
      PlatformExportSettingsStore settings = context.getBean(PlatformExportSettingsStore.class);
      TenantAdminService admin = context.getBean(TenantAdminService.class);
      TenantRowLock tenantLock = context.getBean(TenantRowLock.class);
      JdbcTemplate jdbc = context.getBean(JdbcTemplate.class);
      TransactionTemplate transactions =
          new TransactionTemplate(context.getBean(PlatformTransactionManager.class));

      out.println(
          "READY db="
              + jdbc.queryForObject("select database()", String.class)
              + " tenant="
              + tenant
              + " tenants="
              + jdbc.queryForObject("select count(*) from tenants", Long.class));
      switch (scenario) {
        case "reserve-barrier" -> {
          awaitGo(in);
          report(out, () -> quota.reserve(tenant, day, rows));
        }
        case "reserve" -> report(out, () -> quota.reserve(tenant, day, rows));
        case "legacy-reserve-barrier" -> {
          awaitGo(in);
          report(out, () -> legacyReserve(transactions, jdbc, tenant, day, rows));
        }
        case "hold-tenant-lock-then-reserve" ->
            holdTenantLockAndReserve(out, in, transactions, tenantLock, quota, jdbc, tenant, day, rows);
        case "set-quota-barrier" -> {
          awaitGo(in);
          // 先开启事务再发 SUBMITTED：父进程读到这一行时改额事务已经在数据库里，下一条语句
          // 就是 tenants 行锁，因此“等待方进入数据库”只依赖一个真实进程事件，不依赖计时。
          // setQuota 抛错时事务回滚，原始异常仍由 report 输出。
          report(out, () -> setQuotaInTransaction(out, transactions, jdbc, admin, tenant, limit, enforced, false));
        }
        case "set-quota-hold" -> {
          awaitGo(in);
          // 可控反例场景（QG-4 R4）：SUBMITTED 与 LOCKING 发出后，在下一条生产 SQL 之前等待
          // 父进程 unhold。父进程借此强制构造“B 已声明意图但语句尚未发出”的窗口。
          report(out, () -> setQuotaInTransaction(out, in, transactions, jdbc, admin, tenant, limit, enforced, true));
        }
        case "settings-update" ->
            report(
                out,
                () -> {
                  PlatformExportSettingsStore.Settings updated =
                      settings.updateDailyDefaultRows(rows, "qg4-worker", "QG4-D01");
                  out.println("SETTINGS version=" + updated.version());
                });
        case "legacy-set-quota-read-barrier" ->
            legacySetQuotaReadAndWrite(out, in, transactions, jdbc, tenant, day, limit);
        default -> throw new IllegalArgumentException("unknown scenario: " + scenario);
      }
      out.println("DONE");
    }
  }

  /**
   * 在改额事务内发出 SUBMITTED 与 LOCKING 事件，再调用生产 {@code setQuota}。LOCKING 的连接身份
   * 用同一 {@link JdbcTemplate} 在同一事务内查询得到——它就是随后 {@code tenantLock.lock} 的
   * {@code FOR UPDATE} 所使用的连接（Spring 事务绑定保证同一连接），因此父进程可用它把锁视图
   * 中的等待行精确归因到这条真实改额事务，而不是任何辅助连接。
   *
   * <p>{@code holdBeforeSql} 为 true 时在调用 {@code setQuota} 之前等待父进程的 {@code unhold}
   * 屏障：这是测试用来强制构造“已声明意图、语句未发出”窗口的唯一手段，屏障不是计时。
   */
  private static void setQuotaInTransaction(
      PrintStream out,
      TransactionTemplate transactions,
      JdbcTemplate jdbc,
      TenantAdminService admin,
      long tenant,
      long limit,
      boolean enforced,
      boolean holdBeforeSql) {
    setQuotaInTransaction(out, null, transactions, jdbc, admin, tenant, limit, enforced, holdBeforeSql);
  }

  private static void setQuotaInTransaction(
      PrintStream out,
      BufferedReader in,
      TransactionTemplate transactions,
      JdbcTemplate jdbc,
      TenantAdminService admin,
      long tenant,
      long limit,
      boolean enforced,
      boolean holdBeforeSql) {
    transactions.executeWithoutResult(
        status -> {
          TenantContext.set(tenant);
          try {
            out.println("SUBMITTED");
            out.flush();
            long connectionId = Objects.requireNonNull(
                jdbc.queryForObject("select connection_id()", Long.class));
            out.println("LOCKING " + connectionId);
            out.flush();
            if (holdBeforeSql && !awaitLine(in, "unhold"))
              throw new IllegalStateException("未收到 unhold");
            admin.setQuota(QUOTA_KEY, limit, enforced, "qg4-worker");
          } finally {
            TenantContext.clear();
          }
        });
  }

  /** 持有租户行锁并保持事务打开；父进程用 MySQL 锁视图确认第二个进程真的在等待后才发 RELEASE。 */
  private static void holdTenantLockAndReserve(
      PrintStream out,
      BufferedReader in,
      TransactionTemplate transactions,
      TenantRowLock tenantLock,
      DailyExportQuota quota,
      JdbcTemplate jdbc,
      long tenant,
      String day,
      long rows)
      throws Exception {
    transactions.executeWithoutResult(
        status -> {
          TenantContext.set(tenant);
          try {
            tenantLock.lock(tenant);
            long connectionId = Objects.requireNonNull(
                jdbc.queryForObject("select connection_id()", Long.class));
            out.println("LOCKED " + connectionId);
            if (!awaitRelease(in)) throw new IllegalStateException("未收到 RELEASE");
            quota.reserve(tenant, day, rows);
          } finally {
            TenantContext.clear();
          }
        });
    out.println("COMMITTED");
  }

  /**
   * test-only 复刻 QG 之前的 reserve 形态：先读用量，再无条件下加。它故意不取租户行锁、不做
   * “剩余额度”条件更新，只用于证明缺少锁协定时两个进程可以写出双倍用量。
   */
  private static void legacyReserve(
      TransactionTemplate transactions, JdbcTemplate jdbc, long tenant, String day, long rows) {
    transactions.executeWithoutResult(
        status -> {
          Long used =
              jdbc.queryForObject(
                  "select used_rows from dataset_export_usage where tenant_id=? and usage_day=?",
                  Long.class,
                  tenant,
                  day);
          System.out.println("LEGACY used=" + used);
          jdbc.update(
              "update dataset_export_usage set used_rows=used_rows+? where tenant_id=? and usage_day=?",
              rows,
              tenant,
              day);
        });
  }

  /**
   * test-only 复刻 QG 之前的 setQuota 形态：先在事务里读额度与用量，等另一进程完成 reserve 后
   * 再写额度，从而构造“额度低于已提交用量”的双旧快照。当前生产路径由 M7 用例证明不再出现。
   */
  private static void legacySetQuotaReadAndWrite(
      PrintStream out,
      BufferedReader in,
      TransactionTemplate transactions,
      JdbcTemplate jdbc,
      long tenant,
      String day,
      long limit)
      throws Exception {
    transactions.executeWithoutResult(
        status -> {
          Long current =
              jdbc.queryForObject(
                  "select limit_value from tenant_quotas where tenant_id=? and quota_key=?",
                  Long.class,
                  tenant,
                  QUOTA_KEY);
          Long used =
              jdbc.queryForObject(
                  "select coalesce(sum(used_rows),0) from dataset_export_usage where tenant_id=? and usage_day=?",
                  Long.class,
                  tenant,
                  day);
          out.println("READ limit=" + current + " used=" + used);
          if (!awaitRelease(in)) throw new IllegalStateException("未收到 RELEASE");
          jdbc.update(
              "update tenant_quotas set limit_value=? where tenant_id=? and quota_key=?",
              limit,
              tenant,
              QUOTA_KEY);
        });
    out.println("COMMITTED");
  }

  private static void awaitGo(BufferedReader in) {
    if (!awaitLine(in, "GO")) throw new IllegalStateException("未收到 GO");
  }

  private static boolean awaitRelease(BufferedReader in) {
    return awaitLine(in, "RELEASE");
  }

  private static boolean awaitLine(BufferedReader in, String expected) {
    try {
      String line;
      while ((line = in.readLine()) != null) if (expected.equals(line.trim())) return true;
      return false;
    } catch (java.io.IOException error) {
      throw new IllegalStateException("读取父进程指令失败", error);
    }
  }

  private static void report(PrintStream out, ThrowingRunnable action) {
    try {
      action.run();
      out.println("RESULT OK");
    } catch (Exception error) {
      out.println(
          "RESULT ERROR "
              + error.getClass().getSimpleName()
              + " | "
              + String.valueOf(error.getMessage()).replaceAll("\\s+", " "));
    }
  }

  private static String require(Map<String, String> env, String key) {
    String value = env.get(key);
    if (value == null || value.isBlank())
      throw new IllegalStateException("missing environment variable " + key);
    return value;
  }

  @FunctionalInterface
  private interface ThrowingRunnable {
    void run() throws Exception;
  }
}
