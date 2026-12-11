package com.gmweb.queryexecution.approval;

import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Objects;

/**
 * 审批指纹入口（R5 §3.2）：完整事实快照 → 规范编码 → SHA-256 小写 64 位 hex。
 *
 * <p>无状态纯函数；同一快照必得同一指纹，任一有效绑定事实变化指纹不同。
 * 指纹本身不做授权/幂等存储/生命周期判断；不查锚、不返回 409 —— 那是
 * 后续受理方基于本指纹实现的复用/冲突行为（R5 §3.3）。
 *
 * <p>输出仅 64 位小写 hex；规范字节不落日志、不进审计、不 toString。
 */
public final class ApprovalFingerprintCalculator {

  private final ApprovalCanonicalEncoder encoder = new ApprovalCanonicalEncoder();

  /**
   * 计算完整审批事实指纹。
   *
   * @param snapshot 创建时冻结的完整事实快照（F-1..F-11）
   * @return 64 字符小写 hex；同快照稳定，任一绑定事实变化即不同
   */
  public String fingerprint(ApprovalFactSnapshot snapshot) {
    Objects.requireNonNull(snapshot, "snapshot");
    byte[] canonical = encoder.encode(snapshot);
    try {
      byte[] digest = MessageDigest.getInstance("SHA-256").digest(canonical);
      return HexFormat.of().formatHex(digest);
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException("SHA-256 unavailable", e);
    }
  }
}
