package com.gmweb.service;

/** Narrow access to the existing target URI syntax; this is not outbound authorization. */
public final class ApprovalTargetCanonicalValues {
  private ApprovalTargetCanonicalValues() {}

  public static boolean isCanonicalEndpoint(String endpoint) {
    try {
      return endpoint != null && endpoint.equals(TenantApprovalTargetUri.parse(endpoint).endpoint());
    } catch (RuntimeException ignored) {
      return false;
    }
  }

  public static boolean isCanonicalHost(String host) {
    try {
      return host != null && host.equals(TenantApprovalTargetUri.host(host));
    } catch (RuntimeException ignored) {
      return false;
    }
  }
}
