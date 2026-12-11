package com.gmweb.queryexecution.approval.decision;

import java.util.Locale;
import java.util.regex.Pattern;

/**
 * 审批指纹格式校验（R3 §2.2）：只接受恰好 64 位 ASCII hex，不 trim。
 *
 * <p>合法大写在接受后按 {@link Locale#ROOT} 规范为小写再交内核比较；响应始终使用行内
 * 小写指纹。校验发生在任何数据库访问之前，错误只携带固定字段消息。
 */
final class ApprovalFingerprintValidator {

  private static final Pattern HEX64 = Pattern.compile("^[0-9a-fA-F]{64}$");

  private ApprovalFingerprintValidator() {}

  static String requireValid(String raw) {
    if (raw == null)
      throw new ApprovalDecisionRequestException(
          ApprovalDecisionRequestException.Kind.REQUIRED,
          "必须提供审批指纹",
          "必须提供审批指纹");
    if (!HEX64.matcher(raw).matches())
      throw new ApprovalDecisionRequestException(
          ApprovalDecisionRequestException.Kind.INVALID,
          "审批指纹必须为完整64位hex",
          "必须为完整64位hex");
    return raw.toLowerCase(Locale.ROOT);
  }
}
