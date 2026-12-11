package com.gmweb.service;

import com.gmweb.approvaltarget.config.ApprovalConfigUri;

/** Legacy facade; normalization remains pure syntax and does not authorize a destination. */
final class TenantApprovalTargetUri {
  private TenantApprovalTargetUri() {}
  record Canonical(String endpoint, String host, int port) {
    @Override public String toString() { return "TenantApprovalTargetUri.Canonical"; }
  }
  static Canonical parse(String endpoint) {
    try {
      var value = ApprovalConfigUri.parse(endpoint);
      return new Canonical(value.endpoint(), value.host(), value.port());
    } catch (RuntimeException ignored) { throw new IllegalArgumentException("invalid URI"); }
  }
  static String host(String input) {
    try { return ApprovalConfigUri.host(input); }
    catch (RuntimeException ignored) { throw new IllegalArgumentException("invalid URI"); }
  }
}
