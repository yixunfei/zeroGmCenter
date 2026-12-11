package com.gmweb.approvaltarget.owner;

import com.gmweb.service.ApprovalTargetCanonicalValues;
import java.text.Normalizer;

final class OwnerInput {
  private OwnerInput() {}

  static long positive(long value) {
    if (value <= 0) throw invalid();
    return value;
  }

  static int port(int value) {
    if (value < 1 || value > 65535) throw invalid();
    return value;
  }

  static <T> T required(T value) {
    if (value == null) throw invalid();
    return value;
  }

  static String text(String value, int max) {
    if (value == null || value.isEmpty() || value.length() > max
        || value.codePoints().anyMatch(c -> (c >= Character.MIN_SURROGATE && c <= Character.MAX_SURROGATE)
            || Character.isWhitespace(c) || Character.isSpaceChar(c) || Character.isISOControl(c))
        || !Normalizer.isNormalized(value, Normalizer.Form.NFC)) throw invalid();
    return value;
  }

  static String ref(String value) { return text(value, 128); }
  static String version(String value) { return text(value, 64); }
  static String stableId(String value) { return text(value, 256); }
  static String endpoint(String value) {
    text(value, 512);
    if (!ApprovalTargetCanonicalValues.isCanonicalEndpoint(value)) throw invalid();
    return value;
  }
  static String host(String value) {
    text(value, 253);
    if (!ApprovalTargetCanonicalValues.isCanonicalHost(value)) throw invalid();
    return value;
  }
  static OwnerContractException invalid() { return new OwnerContractException(); }
}
