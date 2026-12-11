package com.gmweb.service;

import com.gmweb.approvaltarget.config.ApprovalConfigValues.Absent;
import com.gmweb.approvaltarget.config.ApprovalConfigValues.Invalid;
import com.gmweb.approvaltarget.config.ApprovalConfigValues.Present;
import com.gmweb.approvaltarget.config.ApprovalConfigValues.TenantFact;
import com.gmweb.approvaltarget.owner.ApprovalConfigPublicationGate;
import com.gmweb.approvaltarget.owner.ApprovalConfigPublicationGate.ConfigRead;
import com.gmweb.approvaltarget.owner.ApprovalConfigPublicationGate.ConfigSource;
import com.gmweb.approvaltarget.owner.ApprovalConfigPublicationGate.ConfigView;
import com.gmweb.approvaltarget.owner.ApprovalConfigPublicationGate.InvalidView;
import com.gmweb.approvaltarget.owner.ApprovalConfigPublicationGate.NotConfiguredView;
import com.gmweb.approvaltarget.owner.ApprovalConfigPublicationGate.PresentView;
import com.gmweb.approvaltarget.owner.ApprovalOwnerLocalReads;
import com.gmweb.approvaltarget.owner.ApprovalOwnerLocalReads.TargetCopy;
import com.gmweb.approvaltarget.owner.ApprovalOwnerLocalReads.TargetRequests;
import com.gmweb.approvaltarget.owner.ApprovalTargetDecisionReducer.Network;
import com.gmweb.approvaltarget.owner.ApprovalTargetDecisionReducer.Ownership;
import com.gmweb.approvaltarget.owner.ApprovalTargetDecisionReducer.Secret;
import com.gmweb.service.ApprovalConfigRequestPlanner.Disabled;
import com.gmweb.service.ApprovalConfigRequestPlanner.Planned;
import com.gmweb.service.ApprovalConfigRequestPlanner.TargetPlan;
import com.gmweb.service.LegacyApprovalRecipients.Reference;
import java.util.ArrayList;
import java.util.List;

/**
 * Batch-local value reading only. The future caller must first establish an eligible same-route
 * result, authoritative business-user incarnations and a trusted event; this class proves none.
 */
final class ApprovalConfigLocalReader {
  private static final Unavailable UNAVAILABLE = new Unavailable();
  private final ApprovalConfigPublicationGate gate;
  private final ApprovalOwnerLocalReads localReads;

  ApprovalConfigLocalReader() { this(new ApprovalConfigPublicationGate(), new ApprovalOwnerLocalReads()); }

  ApprovalConfigLocalReader(ApprovalConfigPublicationGate gate, ApprovalOwnerLocalReads localReads) {
    if (gate == null || localReads == null) throw new IllegalArgumentException("CONFIG_LOCAL_READ_UNAVAILABLE");
    this.gate = gate;
    this.localReads = localReads;
  }

  sealed interface Result permits ReadDisabled, Completed, Unavailable {}

  /** Only the CONFIG read is complete; this is not an event or delivery decision. */
  static final class ReadDisabled implements Result {
    private final ConfigSource source;
    private final Present fact;
    private ReadDisabled(ConfigSource source, Present fact) { this.source = source; this.fact = fact; }
    ConfigSource source() { return source; }
    Present fact() { return fact; }
    @Override public String toString() { return "ReadDisabled"; }
  }

  static final class Completed implements Result {
    private final ConfigSource source;
    private final TenantFact fact;
    private final List<TargetPlan> targets;
    private final ApprovalOwnerLocalReads.Completed owners;
    private Completed(ConfigSource source, TenantFact fact, List<TargetPlan> targets,
        ApprovalOwnerLocalReads.Completed owners) {
      this.source = source;
      this.fact = fact;
      this.targets = List.copyOf(targets);
      this.owners = owners;
    }
    ConfigSource source() { return source; }
    TenantFact fact() { return fact; }
    List<TargetPlan> targets() { return targets; }
    ApprovalOwnerLocalReads.Completed owners() { return owners; }
    @Override public String toString() { return "Completed"; }
  }

  static final class Unavailable implements Result {
    private Unavailable() {}
    String code() { return "CONFIG_LOCAL_READ_UNAVAILABLE"; }
    @Override public String toString() { return "Unavailable"; }
  }

  Result read(long eventTenantId, List<Reference> references) {
    try {
      List<Reference> snapshot = ApprovalConfigRequestPlanner.freezeReferences(eventTenantId, references);
      var opened = gate.open(eventTenantId);
      if (!(opened instanceof ConfigRead read)) return UNAVAILABLE;
      return readCaptured(eventTenantId, snapshot, read);
    } catch (Throwable ignored) {
      return UNAVAILABLE;
    }
  }

  private Result readCaptured(long tenant, List<Reference> references, ConfigRead read) {
    Result staged = UNAVAILABLE;
    boolean viewed = false, failed = false;
    try {
      ConfigView view = read.view();
      viewed = true;
      TenantFact fact = factFrom(view);
      var plan = ApprovalConfigRequestPlanner.plan(tenant, references, fact);
      if (plan instanceof Disabled && fact instanceof Present present) {
        staged = new ReadDisabled(view.source(), present);
      } else if (plan instanceof Planned planned) {
        List<TargetPlan> targets = planned.targets();
        if (targets.size() != references.size()) throw new IllegalStateException();
        List<TargetRequests> requests = new ArrayList<>(targets.size());
        for (int i = 0; i < targets.size(); i++) {
          TargetPlan target = targets.get(i);
          if (target == null || target.reference() != references.get(i) || target.requests() == null)
            throw new IllegalStateException();
          requests.add(target.requests());
        }
        var owners = localReads.read(tenant, List.copyOf(requests));
        if (!(owners instanceof ApprovalOwnerLocalReads.Completed completed)
            || !associated(requests, completed.targets())) throw new IllegalStateException();
        staged = new Completed(view.source(), fact, targets, completed);
      } else {
        throw new IllegalStateException();
      }
    } catch (Throwable ignored) {
      failed = true;
    } finally {
      if (viewed) {
        try { read.finishRead(); } catch (Throwable ignored) { failed = true; }
      }
      try { read.close(); } catch (Throwable ignored) { failed = true; }
    }
    return failed ? UNAVAILABLE : staged;
  }

  private static TenantFact factFrom(ConfigView view) {
    if (view instanceof PresentView present) return new Present(present.binding());
    if (view instanceof NotConfiguredView) return new Absent();
    if (view instanceof InvalidView invalid) return new Invalid(invalid.code(), invalid.partials());
    throw new IllegalStateException();
  }

  /** Negative copies have no identity fields: their position is supplied by the concrete bridge. */
  private static boolean associated(List<TargetRequests> requests, List<TargetCopy> copies) {
    if (copies == null || copies.size() != requests.size()) return false;
    for (int i = 0; i < requests.size(); i++) {
      TargetRequests request = requests.get(i);
      TargetCopy copy = copies.get(i);
      if (copy == null || !ownershipMatches(request, copy) || !networkMatches(request, copy)
          || !secretMatches(request, copy)) return false;
    }
    return true;
  }

  private static boolean ownershipMatches(TargetRequests request, TargetCopy copy) {
    if (request.ownership().isEmpty())
      return copy.ownership() == Ownership.NOT_EVALUATED && copy.ownershipBinding().isEmpty();
    if (copy.ownership() == Ownership.INVALID) return copy.ownershipBinding().isEmpty();
    return copy.ownership() == Ownership.VALID && copy.ownershipBinding().isPresent()
        && request.ownership().get().equals(copy.ownershipBinding().get().request());
  }

  private static boolean networkMatches(TargetRequests request, TargetCopy copy) {
    if (request.network().isEmpty()) return copy.network() == Network.NOT_EVALUATED
        && copy.networkBinding().isEmpty() && copy.addressTable().isEmpty();
    if (copy.network() == Network.DENIED)
      return copy.networkBinding().isEmpty() && copy.addressTable().isEmpty();
    return copy.network() == Network.APPROVED && copy.networkBinding().isPresent()
        && copy.addressTable().isPresent() && request.network().get().equals(copy.networkBinding().get().request());
  }

  private static boolean secretMatches(TargetRequests request, TargetCopy copy) {
    if (request.secret().isEmpty()) return copy.secret() == Secret.NOT_EVALUATED && copy.secretBinding().isEmpty();
    if (copy.secret() == Secret.MISSING) return copy.secretBinding().isEmpty();
    if (copy.secret() != Secret.CURRENT || copy.secretBinding().isEmpty()) return false;
    var expected = request.secret().get();
    var actual = copy.secretBinding().get();
    return expected.tenantId() == actual.tenantId() && expected.secretRef().equals(actual.secretRef());
  }

  @Override public String toString() { return "ApprovalConfigLocalReader"; }
}
