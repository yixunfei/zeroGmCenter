package com.gmweb.queryexecution.approval;

/**
 * P-3 批准 TTL 的唯一解析规则（R3 §5.1）。
 *
 * <p>属性 {@code app.platform.query.approval-approved-ttl-seconds} 的唯一解释：trim 后
 * {@link Long#parseLong(String)}；缺失/空白 → NOT_CONFIGURED；解析失败或溢出 → INVALID；
 * {@code <= 0} → NON_POSITIVE；正数 → Configured。HTTP 请求门禁与裁决内核共用本类，
 * 禁止形成第二套可漂移的 TTL 解析。结果不记录、不回显原始属性值。
 */
public final class ApprovedTtlPolicy {

  private ApprovedTtlPolicy() {}

  public static Result parse(String raw) {
    if (raw == null || raw.isBlank()) return new Unavailable(Reason.NOT_CONFIGURED);
    long seconds;
    try {
      seconds = Long.parseLong(raw.trim());
    } catch (NumberFormatException invalid) {
      return new Unavailable(Reason.INVALID);
    }
    if (seconds <= 0) return new Unavailable(Reason.NON_POSITIVE);
    return new Configured(seconds);
  }

  /** 解析结果；只有 {@link Configured} 表示裁决入口可用。 */
  public sealed interface Result permits Configured, Unavailable {}

  /** 可用配置：显式正数秒。 */
  public record Configured(long seconds) implements Result {}

  /** 不可用配置；reason 是稳定受控原因码。 */
  public record Unavailable(Reason reason) implements Result {
    public String message() {
      return switch (reason) {
        case NOT_CONFIGURED -> "P-3 批准TTL未配置，裁决入口禁用";
        case INVALID -> "P-3 批准TTL配置非法，裁决入口禁用";
        case NON_POSITIVE -> "P-3 批准TTL必须为正值，裁决入口禁用";
      };
    }
  }

  /** 不可用原因；只用于受控日志/异常措辞，不包含原始属性值。 */
  public enum Reason {
    NOT_CONFIGURED,
    INVALID,
    NON_POSITIVE
  }
}
