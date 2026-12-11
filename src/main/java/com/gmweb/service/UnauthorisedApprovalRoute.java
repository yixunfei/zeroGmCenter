package com.gmweb.service;

import java.util.List;

/** Configuration candidates only: neither authorization nor a usable delivery target. */
public final class UnauthorisedApprovalRoute {
  private UnauthorisedApprovalRoute() {}

  public enum Status { DISABLED, NO_ROUTE, ROUTE_INVALID, CANDIDATES }
  public enum Channel { PRIVATE_IM, PRIVATE_WEBHOOK }
  public enum Error {
    NONE, LOAD_FAILED, INPUT_BUDGET, INPUT_INVALID, TOP_LEVEL_INVALID,
    TENANT_LIMIT, TENANT_INVALID, USER_LIMIT, REVISION_REUSED, REVISION_LIMIT
  }

  public record Binding(long tenantId, long userId, String targetRef, Channel channel) {
    @Override public String toString() {
      return "UnauthorisedBinding[tenantId=" + tenantId + ", userId=" + userId + "]";
    }
  }

  public record Snapshot(long tenantId, String revision, String contentVersion, boolean globalEnabled,
      boolean tenantEnabled, Status status, Error error, List<Binding> bindings) {
    public Snapshot {
      bindings = List.copyOf(bindings);
    }

    @Override public String toString() {
      return "UnauthorisedSnapshot[tenantId=" + tenantId + ", status=" + status
          + ", error=" + error + ", candidates=" + bindings.size() + "]";
    }
  }
}
