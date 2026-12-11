package com.gmweb.service;

import com.gmweb.service.PlatformExportSettingsException.Reason;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * 平台默认日额度 D 的唯一读写入口（QUOTA-GOVERNANCE R2 §4.2）。
 *
 * <p>裁决读 {@link #lockedDailyDefaultRows()} 必须在调用方事务内、且在取得租户行锁之后调用，形成
 * {@code tenants → platform_export_settings} 的固定锁序；本类不缓存、不读取实例配置、不写 audit_logs。
 * 配置写只触碰设置行与其 history（同事务），history 无外键，不取租户锁。
 */
@Service
public class PlatformExportSettingsStore {
  private static final long SETTINGS_ID = 1L;
  private static final int OPERATOR_MAX_LENGTH = 120;
  private static final int NOTE_MAX_LENGTH = 200;

  private final JdbcTemplate jdbc;

  public PlatformExportSettingsStore(JdbcTemplate jdbc) {
    this.jdbc = jdbc;
  }

  /**
   * 单行锁定读：缺失或非正值为配置损坏（受控异常），JDBC/锁等待异常原样传播。
   * MANDATORY 传播使“无事务直读”直接失败，避免退化为无锁快照读。
   */
  @Transactional(propagation = Propagation.MANDATORY)
  public long lockedDailyDefaultRows() {
    return lock().dailyDefaultRows();
  }

  /**
   * 受控写入协议：锁定读 → 校验 → 版本 CAS → 同事务写 history。0 行更新为并发冲突，不静默重试。
   * 本切片不暴露 HTTP/权限入口（QG-P3 未决）。
   */
  @Transactional
  public Settings updateDailyDefaultRows(long newRows, String updatedBy, String note) {
    requirePositive(newRows);
    String operator = requireOperator(updatedBy);
    String memo = requireNote(note);
    Settings current = lock();
    Instant now = Instant.now();
    int changed =
        jdbc.update(
            "update platform_export_settings set daily_default_rows=?, version=version+1,"
                + " updated_at=?, updated_by=? where id=? and version=?",
            newRows,
            Timestamp.from(now),
            operator,
            SETTINGS_ID,
            current.version());
    if (changed != 1)
      throw new PlatformExportSettingsException(Reason.CONFLICT, "导出默认额度配置已被并发修改");
    long nextVersion = current.version() + 1;
    jdbc.update(
        "insert into platform_export_settings_history(settings_id, old_daily_default_rows,"
            + " new_daily_default_rows, version, updated_by, updated_at, note)"
            + " values(?,?,?,?,?,?,?)",
        SETTINGS_ID,
        current.dailyDefaultRows(),
        newRows,
        nextVersion,
        operator,
        Timestamp.from(now),
        memo);
    return new Settings(newRows, nextVersion);
  }

  private Settings lock() {
    List<Settings> rows =
        jdbc.query(
            "select daily_default_rows, version from platform_export_settings where id=? for update",
            (rs, rowNum) -> new Settings(rs.getLong(1), rs.getLong(2)),
            SETTINGS_ID);
    if (rows.isEmpty())
      throw new PlatformExportSettingsException(Reason.MISSING, "导出默认额度配置缺失");
    Settings settings = rows.get(0);
    // getLong 把 SQL NULL 读成 0：NULL 与非正值同样按配置损坏失败关闭。
    if (settings.dailyDefaultRows() <= 0)
      throw new PlatformExportSettingsException(Reason.INVALID, "导出默认额度配置非法");
    return settings;
  }

  private static void requirePositive(long rows) {
    if (rows <= 0)
      throw new PlatformExportSettingsException(Reason.INVALID, "导出默认额度必须为正数");
  }

  private static String requireOperator(String updatedBy) {
    String operator = updatedBy == null ? "" : updatedBy.trim();
    if (operator.isEmpty() || operator.length() > OPERATOR_MAX_LENGTH)
      throw new PlatformExportSettingsException(Reason.INVALID, "导出默认额度变更操作者非法");
    return operator;
  }

  private static String requireNote(String note) {
    if (note == null) return null;
    String memo = note.trim();
    if (memo.isEmpty()) return null;
    if (memo.length() > NOTE_MAX_LENGTH)
      throw new PlatformExportSettingsException(Reason.INVALID, "导出默认额度变更备注过长");
    return memo;
  }

  /** 设置单行的裁决相关字段；version 只用于配置写 CAS。 */
  public record Settings(long dailyDefaultRows, long version) {}
}
