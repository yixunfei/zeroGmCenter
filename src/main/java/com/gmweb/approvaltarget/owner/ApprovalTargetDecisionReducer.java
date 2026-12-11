package com.gmweb.approvaltarget.owner;

import java.util.List;

/** Pure reduction of already-assessed target-stage facts; no permission, plan or marker. */
public final class ApprovalTargetDecisionReducer {
  private ApprovalTargetDecisionReducer() {}

  public enum Configuration { VALID, INVALID, UNAVAILABLE }
  public enum Ownership { VALID, INVALID, UNAVAILABLE, NOT_EVALUATED }
  public enum Network { APPROVED, DENIED, UNAVAILABLE, NOT_EVALUATED }
  public enum Secret { CURRENT, INVALID, MISSING, UNAVAILABLE, NOT_EVALUATED }
  public enum Decision {
    ALL_VALID, ROUTE_INVALID, PREPARE_FAILED;
    @Override public String toString() { return "Decision"; }
  }

  /** NOT_EVALUATED means a missing invalid configuration field made that check impossible. */
  public record TargetAssessment(Configuration configuration, Ownership ownership,
      Network network, Secret secret) {
    @Override public String toString() { return "TargetAssessment"; }
  }

  public static Decision reduce(List<TargetAssessment> assessments) {
    if (assessments == null) return Decision.PREPARE_FAILED;
    boolean unavailable = false, invalid = false;
    int count = 0;
    try {
      for (TargetAssessment a : assessments) {
        if (++count > 100) return Decision.PREPARE_FAILED;
        if (a == null) { unavailable = true; continue; }
        Configuration c = a.configuration(); Ownership o = a.ownership();
        Network n = a.network(); Secret s = a.secret();
        if (c == null || o == null || n == null || s == null) unavailable = true;
        if (c == Configuration.UNAVAILABLE || o == Ownership.UNAVAILABLE
            || n == Network.UNAVAILABLE || s == Secret.UNAVAILABLE) unavailable = true;
        if (c != Configuration.INVALID && (o == Ownership.NOT_EVALUATED
            || n == Network.NOT_EVALUATED || s == Secret.NOT_EVALUATED)) unavailable = true;
        if (c == Configuration.INVALID || o == Ownership.INVALID || n == Network.DENIED
            || s == Secret.INVALID || s == Secret.MISSING) invalid = true;
      }
    } catch (RuntimeException ignored) {
      return Decision.PREPARE_FAILED;
    }
    if (count == 0 || unavailable) return Decision.PREPARE_FAILED;
    return invalid ? Decision.ROUTE_INVALID : Decision.ALL_VALID;
  }
}
