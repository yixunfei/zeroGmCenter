package com.gmweb.service;

import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * 方言门禁场景（QUOTA-GOVERNANCE QG-3，设计 R2 §9.2/§9.3）：同一组原始 JDBC 用例在 H2
 * （{@code MODE=MySQL}）与真实 MySQL 8.x 上各执行一次，记录数据库实际行为而不是推演。
 *
 * <p>本类不启动 Spring，也不依赖服务层：它只回答“两种方言对 {@code FOR UPDATE}、条件 UPDATE
 * 0/1 行、{@code CHECK > 0}、唯一冲突、反向锁序分别做了什么”。应用层语义由
 * {@link QuotaGovernanceConcurrencyH2Test} 与既有 QG-0/QG-1/QG-2 证据覆盖。
 *
 * <p>所有等待都是“有界等待 + latch 观察”，不使用固定 sleep；失败只记录观察到的异常类别、
 * SQLState 与回滚结果，不声称物理死锁已被“解决”。
 */
final class QuotaDialectGateScenarios {
  static final long WAIT_SECONDS = 10L;
  static final long H2_LOCK_TIMEOUT_MILLIS = 500L;
  static final long MYSQL_LOCK_TIMEOUT_MILLIS = 1_000L;

  private QuotaDialectGateScenarios() {}

  /** 连接目标：由 H2 测试或 MySQL 测试提供。 */
  record Target(String url, String user, String password, String dialect) {
    boolean mysql() {
      return "mysql".equals(dialect);
    }
  }

  // ------------------------------------------------------------------------------ metadata

  static String productVersion(Target target) throws SQLException {
    try (Connection connection = connect(target)) {
      DatabaseMetaData meta = connection.getMetaData();
      return note(meta.getDatabaseProductName() + " " + meta.getDatabaseProductVersion());
    }
  }

  static int transactionIsolation(Target target) throws SQLException {
    try (Connection connection = connect(target)) {
      return connection.getTransactionIsolation();
    }
  }

  // ------------------------------------------------------------------------- locked reads

  /** 租户行 {@code FOR UPDATE}：第二个连接必须等待持有者结束，而不是读到同一行。 */
  static String forUpdateOnTenantRowBlocksSecondConnection(Target target) throws Exception {
    return assertLockedReadBlocks(
        target,
        "select id from tenants where id=1 for update",
        "update tenants set note='committed' where id=1",
        "select count(*) from tenants where id=1 and note='committed'");
  }

  /** 设置单行 {@code FOR UPDATE}：与租户行同样互斥，这是 M11 的方言前提。 */
  static String forUpdateOnSettingsRowBlocksSecondConnection(Target target) throws Exception {
    return assertLockedReadBlocks(
        target,
        "select daily_default_rows from platform_export_settings where id=1 for update",
        "update platform_export_settings set daily_default_rows=1001 where id=1",
        "select count(*) from platform_export_settings where id=1 and daily_default_rows=1001");
  }

  /** 缺失行的锁定读返回 0 行（服务层据此失败关闭），而不是伪装成 0 额度。 */
  static String lockedReadOfMissingSettingsRowReturnsNoRow(Target target) throws Exception {
    prepare(target);
    try (Connection connection = connect(target)) {
      connection.setAutoCommit(false);
      try (Statement statement = connection.createStatement()) {
        statement.executeUpdate("delete from platform_export_settings");
        try (ResultSet rows =
            statement.executeQuery(
                "select daily_default_rows from platform_export_settings where id=1 for update")) {
          if (rows.next()) throw new AssertionError("缺失设置行的锁定读不应返回任何行");
        }
      }
      connection.rollback();
      return note("缺失设置行：FOR UPDATE 返回 0 行");
    }
  }

  /**
   * 用数据库自己的锁等待超时证明第二连接已到达并等待持有者的行锁：等待连接把会话锁等待超时调低，
   * 必须收到该方言的锁等待异常，才允许释放持有者；随后重试锁定读并核对持有者提交的值。
   *
   * <p>这取代了“started latch + 固定 400 ms 未完成”的推断：若等待线程尚未运行、尚未建立连接或
   * 锁定 SQL 尚未发出，future 不会返回数据库超时，用例直接失败，而不是空绿。
   */
  private static String assertLockedReadBlocks(
      Target target, String lockSql, String holderUpdateSql, String verifySql) throws Exception {
    prepare(target);
    ExecutorService pool = Executors.newSingleThreadExecutor();
    try (Connection holder = connect(target)) {
      holder.setAutoCommit(false);
      try (PreparedStatement lock = holder.prepareStatement(lockSql)) {
        lock.executeQuery().close();
      }
      try (Statement statement = holder.createStatement()) {
        statement.executeUpdate(holderUpdateSql);
      }

      Future<Throwable> waiter =
          pool.submit(
              () -> {
                try (Connection second = connectWithLockTimeout(target, lockTimeoutMillis(target))) {
                  second.setAutoCommit(false);
                  try (PreparedStatement lock = second.prepareStatement(lockSql)) {
                    lock.executeQuery().close();
                  }
                  second.rollback();
                  return null;
                } catch (Throwable error) {
                  return error;
                }
              });

      Throwable failure;
      try {
        failure = waiter.get(WAIT_SECONDS, TimeUnit.SECONDS);
      } catch (TimeoutException timeout) {
        throw new AssertionError(
            "等待方未在限定时间内返回数据库锁超时，不能证明其已在数据库中等待", timeout);
      }
      if (failure == null) throw new AssertionError("第二个连接未被 FOR UPDATE 阻塞：" + lockSql);
      assertLockTimeout(target, failure);

      holder.commit();

      try (Connection retry = connect(target)) {
        retry.setAutoCommit(false);
        try (PreparedStatement lock = retry.prepareStatement(lockSql)) {
          lock.executeQuery().close();
        }
        long matched = scalar(retry, verifySql);
        if (matched != 1L)
          throw new AssertionError(
              "持有者提交后重试读取不符：期望 1，实际 " + matched + "；" + verifySql);
        retry.rollback();
      }
      return note(
          "FOR UPDATE 阻塞成立（"
              + shortSql(lockSql)
              + "）：等待方收到数据库锁超时 "
              + describe(failure)
              + "；持有者提交后重试读取成功");
    } finally {
      pool.shutdownNow();
    }
  }

  /** 只按当前方言断言锁等待异常类别；H2 与 MySQL 的错误码不互相外推。 */
  private static void assertLockTimeout(Target target, Throwable failure) {
    SQLException sql = sqlException(failure);
    if (sql == null) throw new AssertionError("未观察到 SQL 锁等待异常", failure);
    String message = sql.getMessage() == null ? "" : sql.getMessage();
    if (target.mysql()) {
      if (sql.getErrorCode() != 1205)
        throw new AssertionError(
            "MySQL 锁等待超时错误码应为 1205，实际 " + describe(failure), failure);
      if (!message.toLowerCase(Locale.ROOT).contains("lock wait timeout"))
        throw new AssertionError("MySQL 异常消息不是 lock wait timeout：" + describe(failure), failure);
    } else {
      if (sql.getErrorCode() != 50200)
        throw new AssertionError(
            "H2 锁等待超时错误码应为 50200，实际 " + describe(failure), failure);
      if (!message.toLowerCase(Locale.ROOT).contains("timeout"))
        throw new AssertionError("H2 异常消息不含 timeout：" + describe(failure), failure);
    }
    note("锁等待异常类别：" + describe(failure));
  }

  private static SQLException sqlException(Throwable error) {
    Throwable current = error;
    while (current != null) {
      if (current instanceof SQLException sql) return sql;
      current = current.getCause();
    }
    return null;
  }

  // ----------------------------------------------------------------------- conditional DML

  /** 条件 UPDATE 的 0/1 行语义：这是额度裁决的“受影响行数即裁决结果”。 */
  static String conditionalUpdateReportsZeroOrOneRow(Target target) throws Exception {
    prepare(target);
    try (Connection connection = connect(target)) {
      connection.setAutoCommit(false);
      int refused;
      try (PreparedStatement statement =
          connection.prepareStatement(
              "update dataset_export_usage set used_rows=used_rows+? where tenant_id=1"
                  + " and usage_day=? and used_rows<=?")) {
        statement.setLong(1, 3L);
        statement.setString(2, "2026-10-22");
        statement.setLong(3, 5L - 3L);
        refused = statement.executeUpdate();
      }
      int accepted;
      try (PreparedStatement statement =
          connection.prepareStatement(
              "update dataset_export_usage set used_rows=used_rows+? where tenant_id=1"
                  + " and usage_day=? and used_rows<=?")) {
        statement.setLong(1, 3L);
        statement.setString(2, "2026-10-22");
        statement.setLong(3, 10L - 3L);
        accepted = statement.executeUpdate();
      }
      connection.commit();
      if (refused != 0) throw new AssertionError("超额条件 UPDATE 应为 0 行，实际 " + refused);
      if (accepted != 1) throw new AssertionError("额度内条件 UPDATE 应为 1 行，实际 " + accepted);
      long used = scalar(connection, "select used_rows from dataset_export_usage where tenant_id=1");
      if (used != 8L) throw new AssertionError("条件 UPDATE 后 used_rows 应为 8，实际 " + used);
      return note("条件 UPDATE：超额 0 行、额度内 1 行、used_rows=8");
    }
  }

  /** {@code CHECK (daily_default_rows > 0)} 在两种方言都拒绝 0/负值，且行保持原值。 */
  static String checkConstraintRejectsNonPositiveDefault(Target target) throws Exception {
    prepare(target);
    SQLException observed = null;
    try (Connection connection = connect(target)) {
      try (PreparedStatement statement =
          connection.prepareStatement(
              "update platform_export_settings set daily_default_rows=0 where id=1")) {
        statement.executeUpdate();
      } catch (SQLException error) {
        observed = error;
      }
      if (observed == null) throw new AssertionError("CHECK 约束未拒绝 daily_default_rows=0");
      long value = scalar(connection, "select daily_default_rows from platform_export_settings where id=1");
      if (value != 1_000L) throw new AssertionError("CHECK 拒绝后原值应保持 1000，实际 " + value);
      return note(
          "CHECK 拒绝非正值：SQLState="
              + observed.getSQLState()
              + ", errorCode="
              + observed.getErrorCode()
              + "，原值保持");
    }
  }

  /** 主键/唯一冲突原样抛出（不被吞并为成功）。 */
  static String uniqueConflictOnUsageKeyPropagates(Target target) throws Exception {
    prepare(target);
    SQLException observed = null;
    try (Connection connection = connect(target)) {
      try (PreparedStatement statement =
          connection.prepareStatement(
              "insert into dataset_export_usage(tenant_id,usage_day,used_rows) values(1,?,0)")) {
        statement.setString(1, "2026-10-22");
        statement.executeUpdate();
      } catch (SQLException error) {
        observed = error;
      }
      if (observed == null) throw new AssertionError("重复 (tenant_id, usage_day) 未被拒绝");
      String state = observed.getSQLState() == null ? "" : observed.getSQLState();
      if (!state.startsWith("23")) throw new AssertionError("冲突 SQLState 非 23 类：" + state);
      long rows = scalar(connection, "select count(*) from dataset_export_usage where tenant_id=1");
      if (rows != 1L) throw new AssertionError("冲突后 usage 行数应仍为 1，实际 " + rows);
      return note("唯一冲突：SQLState=" + state + "，行数不变");
    }
  }

  // ---------------------------------------------------------------------------- lock order

  /**
   * 固定锁序正例：两个连接都按 {@code tenants → settings → usage} 取得锁，必须串行完成、合计正确、
   * 无异常。这是 §4.3 锁序在两种方言上的正向证据。
   */
  static String fixedLockOrderCompletesForTwoConnections(Target target) throws Exception {
    prepare(target);
    ExecutorService pool = Executors.newFixedThreadPool(2);
    try {
      CountDownLatch ready = new CountDownLatch(2);
      CountDownLatch go = new CountDownLatch(1);
      List<Future<Throwable>> results = new ArrayList<>();
      for (int index = 0; index < 2; index++) {
        results.add(
            pool.submit(
                () -> {
                  try (Connection connection = connect(target)) {
                    connection.setAutoCommit(false);
                    ready.countDown();
                    go.await(WAIT_SECONDS, TimeUnit.SECONDS);
                    try (Statement statement = connection.createStatement()) {
                      statement.executeQuery("select id from tenants where id=1 for update").close();
                      statement
                          .executeQuery(
                              "select daily_default_rows from platform_export_settings"
                                  + " where id=1 for update")
                          .close();
                      int changed =
                          statement.executeUpdate(
                              "update dataset_export_usage set used_rows=used_rows+10"
                                  + " where tenant_id=1 and usage_day='2026-10-22'"
                                  + " and used_rows<=990");
                      if (changed != 1) throw new AssertionError("固定锁序下条件 UPDATE 应命中 1 行");
                    }
                    connection.commit();
                    return null;
                  } catch (Throwable error) {
                    return error;
                  }
                }));
      }
      awaitOrFail(ready);
      go.countDown();
      for (Future<Throwable> result : results) {
        Throwable failure = result.get(WAIT_SECONDS, TimeUnit.SECONDS);
        if (failure != null) throw new AssertionError("固定锁序不应失败", failure);
      }
      try (Connection connection = connect(target)) {
        long used = scalar(connection, "select used_rows from dataset_export_usage where tenant_id=1");
        if (used != 25L) throw new AssertionError("两次 +10 后 used_rows 应为 25，实际 " + used);
      }
      return note("固定锁序：两连接串行完成，used_rows=25");
    } finally {
      pool.shutdownNow();
    }
  }

  /**
   * 反向锁序探针：连接 A 先锁设置行再请求租户行，连接 B 先锁租户行再请求设置行。观察数据库是
   * 检测死锁还是让某一方等待超时，并核对失败方的写入已回滚（幸存方的写入可见、失败方的不可见）。
   */
  static String reverseLockOrderYieldsLockFailureAndRollback(Target target) throws Exception {
    prepare(target);
    ExecutorService pool = Executors.newFixedThreadPool(2);
    try {
      CountDownLatch firstLocksHeld = new CountDownLatch(2);
      CountDownLatch go = new CountDownLatch(1);
      Future<Throwable> settingsFirst =
          pool.submit(
              () -> reverseOrderWriter(target, true, firstLocksHeld, go));
      Future<Throwable> tenantsFirst =
          pool.submit(
              () -> reverseOrderWriter(target, false, firstLocksHeld, go));

      awaitOrFail(firstLocksHeld);
      go.countDown();

      Throwable firstFailure = settingsFirst.get(WAIT_SECONDS, TimeUnit.SECONDS);
      Throwable secondFailure = tenantsFirst.get(WAIT_SECONDS, TimeUnit.SECONDS);
      List<String> failures = new ArrayList<>();
      if (firstFailure != null) failures.add(describe(firstFailure));
      if (secondFailure != null) failures.add(describe(secondFailure));
      if (failures.isEmpty())
        throw new AssertionError("反向锁序未观察到死锁或锁等待失败，与本机数据库行为不符");

      try (Connection connection = connect(target)) {
        long defaultRows =
            scalar(connection, "select daily_default_rows from platform_export_settings where id=1");
        long tenantNote = scalar(connection, "select count(*) from tenants where note is not null");
        boolean settingsWriteVisible = defaultRows == 1L;
        boolean tenantsWriteVisible = tenantNote == 1L;
        if (settingsWriteVisible && tenantsWriteVisible)
          throw new AssertionError("失败方的写入未被回滚：设置行与租户行同时可见");
        if (failures.size() == 1 && !settingsWriteVisible && !tenantsWriteVisible)
          throw new AssertionError("幸存方的写入不可见：回滚边界与观察不符");
        if (failures.size() == 2 && (settingsWriteVisible || tenantsWriteVisible))
          throw new AssertionError("两方都失败却有写入可见：回滚不完整");
        return note(
            "反向锁序：观察到 "
                + failures
                + "；回滚结果 settingsWriteVisible="
                + settingsWriteVisible
                + ", tenantsWriteVisible="
                + tenantsWriteVisible);
      }
    } finally {
      pool.shutdownNow();
    }
  }

  private static Throwable reverseOrderWriter(
      Target target, boolean settingsFirst, CountDownLatch held, CountDownLatch go) {
    try (Connection connection = connect(target)) {
      connection.setAutoCommit(false);
      try (Statement statement = connection.createStatement()) {
        if (settingsFirst) {
          statement
              .executeQuery(
                  "select daily_default_rows from platform_export_settings where id=1 for update")
              .close();
          statement.executeUpdate("update platform_export_settings set daily_default_rows=1 where id=1");
        } else {
          statement.executeQuery("select id from tenants where id=1 for update").close();
          statement.executeUpdate("update tenants set note='reverse' where id=1");
        }
        held.countDown();
        go.await(WAIT_SECONDS, TimeUnit.SECONDS);
        if (settingsFirst) {
          statement.executeQuery("select id from tenants where id=1 for update").close();
        } else {
          statement
              .executeQuery(
                  "select daily_default_rows from platform_export_settings where id=1 for update")
              .close();
        }
        connection.commit();
        return null;
      }
    } catch (Throwable error) {
      return error;
    }
  }

  // ------------------------------------------------------------------------------- fixtures

  private static final String[] RESET = {
    "drop table if exists dataset_export_usage",
    "drop table if exists tenant_quotas",
    "drop table if exists platform_export_settings",
    "drop table if exists tenants",
    "create table tenants (id bigint not null primary key, note varchar(20))",
    "create table platform_export_settings ("
        + " id bigint not null primary key,"
        + " daily_default_rows bigint not null,"
        + " version bigint not null,"
        + " updated_at timestamp not null,"
        + " updated_by varchar(120) not null,"
        + " constraint chk_platform_export_daily_positive check (daily_default_rows > 0),"
        + " constraint chk_platform_export_singleton check (id = 1))",
    "create table dataset_export_usage ("
        + " tenant_id bigint not null,"
        + " usage_day varchar(10) not null,"
        + " used_rows bigint not null,"
        + " primary key (tenant_id, usage_day))",
    "create table tenant_quotas ("
        + " tenant_id bigint not null,"
        + " quota_key varchar(60) not null,"
        + " limit_value bigint not null,"
        + " used_value bigint not null,"
        + " enforced boolean not null,"
        + " updated_at timestamp not null,"
        + " primary key (tenant_id, quota_key))",
    "insert into tenants(id,note) values(1,null)",
    "insert into platform_export_settings(id,daily_default_rows,version,updated_at,updated_by)"
        + " values(1,1000,1,current_timestamp,'seed')",
    "insert into dataset_export_usage(tenant_id,usage_day,used_rows) values(1,'2026-10-22',5)",
    "insert into tenant_quotas(tenant_id,quota_key,limit_value,used_value,enforced,updated_at)"
        + " values(1,'export_rows_per_day',1000,5,true,current_timestamp)"
  };

  static void prepare(Target target) throws SQLException {
    try (Connection connection = connect(target)) {
      connection.setAutoCommit(true);
      for (String sql : RESET) {
        try (Statement statement = connection.createStatement()) {
          statement.execute(sql);
        }
      }
    }
  }

  static Connection connect(Target target) throws SQLException {
    return connect(target, 5_000L);
  }

  static Connection connectWithLockTimeout(Target target, long lockTimeoutMillis) throws SQLException {
    return connect(target, lockTimeoutMillis);
  }

  private static Connection connect(Target target, long lockTimeoutMillis) throws SQLException {
    Connection connection = DriverManager.getConnection(target.url(), target.user(), target.password());
    try (Statement statement = connection.createStatement()) {
      if (target.mysql()) {
        long seconds = Math.max(1L, (lockTimeoutMillis + 999L) / 1_000L);
        statement.execute("set session innodb_lock_wait_timeout=" + seconds);
      } else {
        statement.execute("set lock_timeout " + lockTimeoutMillis);
      }
    }
    return connection;
  }

  static long lockTimeoutMillis(Target target) {
    return target.mysql() ? MYSQL_LOCK_TIMEOUT_MILLIS : H2_LOCK_TIMEOUT_MILLIS;
  }

  static long scalar(Connection connection, String sql) throws SQLException {
    try (Statement statement = connection.createStatement();
        ResultSet rows = statement.executeQuery(sql)) {
      if (!rows.next()) throw new AssertionError("查询无结果：" + sql);
      return rows.getLong(1);
    }
  }

  private static void awaitOrFail(CountDownLatch latch) {
    try {
      if (!latch.await(WAIT_SECONDS, TimeUnit.SECONDS))
        throw new AssertionError("受控事件未在限定时间内到达");
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      throw new AssertionError(interrupted);
    }
  }

  private static String shortSql(String sql) {
    return sql.toLowerCase(Locale.ROOT).contains("platform_export_settings")
        ? "settings 行"
        : "tenants 行";
  }

  /** 观察值同时写入测试日志，作为“数据库实际行为”的原始证据（不依赖断言消息推断）。 */
  private static String note(String observation) {
    System.out.println("[qg3-dialect] " + observation);
    return observation;
  }

  static String describe(Throwable error) {
    Throwable root = error;
    while (root.getCause() != null && root.getCause() != root) root = root.getCause();
    String state = root instanceof SQLException sql ? sql.getSQLState() : null;
    String message = root.getMessage() == null ? "" : root.getMessage();
    if (message.length() > 120) message = message.substring(0, 120);
    return root.getClass().getSimpleName() + (state == null ? "" : "[SQLState=" + state + "]")
        + ": " + message;
  }
}
