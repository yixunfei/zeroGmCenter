package com.gmweb.approvaltarget.config;

import java.text.Normalizer;

final class ApprovalConfigValidation {
  private ApprovalConfigValidation() {}
  static void require(boolean value) { if (!value) throw new ConfigValueException(); }
  static String text(String value, int max) {
    require(value != null && !value.isEmpty() && value.length() <= max
        && Normalizer.isNormalized(value, Normalizer.Form.NFC)
        && value.codePoints().noneMatch(c -> (c >= Character.MIN_SURROGATE && c <= Character.MAX_SURROGATE)
            || Character.isWhitespace(c) || Character.isSpaceChar(c) || Character.isISOControl(c)));
    return value;
  }
  static void positive(long value) { require(value > 0); }
  static void channel(String value) { require("PRIVATE_IM".equals(value) || "PRIVATE_WEBHOOK".equals(value)); }
  static void mode(String value) { require("BEARER".equals(value)); }
  static void protocol(String value) { require("BEARER_V1".equals(value)); }
}
