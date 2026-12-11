package com.gmweb.service;

import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.Map;
import java.util.Objects;

final class AnnouncementReceipt {
  private AnnouncementReceipt() {}

  static boolean confirms(Map<?, ?> receipt, String operationId, Instant expiry) {
    if (receipt == null || !operationId.equals(receipt.get("operationId")) || !Boolean.TRUE.equals(receipt.get("published")))
      return false;
    Object returnedExpiry = receipt.get("expireAt");
    return expiry == null ? returnedExpiry == null : Objects.equals(expiry, time(returnedExpiry));
  }

  static Instant time(Object value) {
    if (!(value instanceof String text)) return null;
    try {
      return Instant.parse(text);
    } catch (DateTimeParseException invalid) {
      return null;
    }
  }
}
