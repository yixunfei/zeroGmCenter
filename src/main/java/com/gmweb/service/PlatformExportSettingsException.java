package com.gmweb.service;

/**
 * 平台默认日额度配置的受控失败（QUOTA-GOVERNANCE R2 §4.5）。
 *
 * <p>与“额度已用完”的 {@link IllegalStateException} 严格区分：配置缺失/非法不能被伪装成超限；JDBC/事务
 * 基础设施失败也不归入本类型，由原始异常传播。消息不含行值或迁移细节。
 */
public class PlatformExportSettingsException extends RuntimeException {
  public enum Reason {
    /** 设置单例行不存在：迁移未完成或被误删。 */
    MISSING,
    /** 行值 NULL 或 ≤0：绕过 CHECK 的写入视为配置损坏。 */
    INVALID,
    /** 版本 CAS 0 行：存在绕过设置行锁的并发写。 */
    CONFLICT
  }

  private final Reason reason;

  public PlatformExportSettingsException(Reason reason, String message) {
    super(message);
    this.reason = reason;
  }

  public Reason reason() {
    return reason;
  }
}
