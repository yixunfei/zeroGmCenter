package com.gmweb.service;

import com.gmweb.approvaltarget.config.ApprovalConfigValues.Absent;
import com.gmweb.approvaltarget.config.ApprovalConfigValues.ConfigCandidate;
import com.gmweb.approvaltarget.config.ApprovalConfigValues.Invalid;
import com.gmweb.approvaltarget.config.ApprovalConfigValues.PartialCandidate;
import com.gmweb.approvaltarget.config.ApprovalConfigValues.Present;
import com.gmweb.approvaltarget.config.ApprovalConfigValues.TenantFact;
import com.gmweb.approvaltarget.owner.ApprovalOwnerLocalReads.TargetRequests;
import com.gmweb.approvaltarget.owner.ApprovalOwnerValues.Channel;
import com.gmweb.approvaltarget.owner.ApprovalOwnerValues.NetworkRequest;
import com.gmweb.approvaltarget.owner.ApprovalOwnerValues.OwnershipRequest;
import com.gmweb.approvaltarget.owner.ApprovalOwnerValues.SecretRequest;
import com.gmweb.approvaltarget.owner.ApprovalTargetDecisionReducer.Configuration;
import com.gmweb.service.LegacyApprovalRecipients.Reference;
import com.gmweb.service.UnauthorisedApprovalRoute.Binding;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/** Pure values only; callers must establish route and CONFIG provenance separately. */
final class ApprovalConfigRequestPlanner {
  private static final int MAX_TARGETS = 100;

  private ApprovalConfigRequestPlanner() {}

  sealed interface Result permits Disabled, Planned {}

  static final class Disabled implements Result {
    private Disabled() {}
    @Override public String toString() { return "Disabled"; }
  }

  static final class Planned implements Result {
    private final List<TargetPlan> targets;
    private Planned(List<TargetPlan> targets) { this.targets = List.copyOf(targets); }
    List<TargetPlan> targets() { return targets; }
    @Override public String toString() { return "Planned"; }
  }

  static final class TargetPlan {
    private final Reference reference;
    private final Configuration configuration;
    private final TargetRequests requests;
    private TargetPlan(Reference reference, Configuration configuration, TargetRequests requests) {
      this.reference = reference;
      this.configuration = configuration;
      this.requests = requests;
    }
    Reference reference() { return reference; }
    Configuration configuration() { return configuration; }
    TargetRequests requests() { return requests; }
    @Override public String toString() { return "TargetPlan"; }
  }

  static final class Failure extends RuntimeException {
    private Failure() { super("CONFIG_REQUEST_PLAN_FAILED", null, false, false); }
    @Override public String toString() { return "Failure"; }
  }

  static Result plan(long eventTenantId, List<Reference> references, TenantFact fact) {
    try {
      if (fact == null) throw new Failure();
      List<Reference> snapshot = freezeReferences(eventTenantId, references);
      if (fact instanceof Present present) {
        var binding = present.binding();
        if (binding.tenantId() != eventTenantId) throw new Failure();
        if (!binding.enabled()) return new Disabled();
        List<TargetPlan> targets = new ArrayList<>(snapshot.size());
        for (Reference reference : snapshot) {
          ConfigCandidate candidate = binding.candidates().get(reference.binding().targetRef());
          targets.add(candidate != null && matches(reference, candidate)
              ? new TargetPlan(reference, Configuration.VALID, completeRequests(candidate, reference.binding()))
              : invalid(reference));
        }
        return new Planned(targets);
      }
      if (fact instanceof Absent) {
        List<TargetPlan> targets = new ArrayList<>(snapshot.size());
        for (Reference reference : snapshot) targets.add(invalid(reference));
        return new Planned(targets);
      }
      if (fact instanceof Invalid invalid) {
        List<TargetPlan> targets = new ArrayList<>(snapshot.size());
        for (Reference reference : snapshot) {
          PartialCandidate partial = invalid.partials().get(reference.binding().targetRef());
          TargetRequests requests = partial != null && matches(reference, partial)
              ? partialRequests(partial, reference.binding()) : emptyRequests();
          targets.add(new TargetPlan(reference, Configuration.INVALID, requests));
        }
        return new Planned(targets);
      }
      throw new Failure();
    } catch (RuntimeException ignored) {
      throw new Failure();
    }
  }

  /** Shared bounded input validation, also used before acquiring a CONFIG read. */
  static List<Reference> freezeReferences(long tenant, List<Reference> references) {
    if (tenant <= 0 || references == null) throw new Failure();
    int size = references.size();
    if (size < 1 || size > MAX_TARGETS) throw new Failure();
    List<Reference> snapshot = new ArrayList<>(size);
    for (Reference reference : references) {
      if (snapshot.size() == size || reference == null) throw new Failure();
      Binding binding = reference.binding();
      if (reference.tenantId() != tenant || reference.userId() <= 0 || binding == null
          || binding.tenantId() != reference.tenantId() || binding.userId() != reference.userId()
          || binding.targetRef() == null || binding.targetRef().length() > 128
          || binding.targetRef().isBlank() || binding.channel() == null)
        throw new Failure();
      snapshot.add(reference);
    }
    if (snapshot.size() != size) throw new Failure();
    return List.copyOf(snapshot);
  }

  private static boolean matches(Reference reference, ConfigCandidate candidate) {
    Binding binding = reference.binding();
    return candidate.tenantId() == reference.tenantId() && candidate.userId() == reference.userId()
        && candidate.targetRef().equals(binding.targetRef()) && candidate.channel().equals(binding.channel().name());
  }

  private static boolean matches(Reference reference, PartialCandidate candidate) {
    Binding binding = reference.binding();
    return candidate.tenantId() == reference.tenantId() && candidate.targetRef().equals(binding.targetRef())
        && candidate.userId().isPresent() && candidate.userId().getAsLong() == reference.userId()
        && candidate.channel().isPresent() && candidate.channel().get().equals(binding.channel().name());
  }

  private static TargetRequests completeRequests(ConfigCandidate candidate, Binding binding) {
    return new TargetRequests(
        Optional.of(new OwnershipRequest(candidate.tenantId(), candidate.userId(), candidate.targetRef(),
            ownerChannel(binding.channel()), candidate.canonicalEndpoint(), candidate.ownershipProofRef(),
            candidate.ownershipProofVersion())),
        Optional.of(new NetworkRequest(candidate.tenantId(), candidate.canonicalHost(), candidate.port(),
            candidate.networkPolicyRef(), candidate.networkPolicyVersion())),
        Optional.of(new SecretRequest(candidate.tenantId(), candidate.secretRef(), candidate.secretVersion())));
  }

  private static TargetRequests partialRequests(PartialCandidate candidate, Binding binding) {
    Optional<OwnershipRequest> ownership = Optional.empty();
    Optional<NetworkRequest> network = Optional.empty();
    Optional<SecretRequest> secret = Optional.empty();
    if (candidate.canonicalEndpoint().isPresent() && candidate.ownershipProofRef().isPresent()
        && candidate.ownershipProofVersion().isPresent()) {
      ownership = Optional.of(new OwnershipRequest(candidate.tenantId(), candidate.userId().getAsLong(),
          candidate.targetRef(), ownerChannel(binding.channel()), candidate.canonicalEndpoint().get(),
          candidate.ownershipProofRef().get(), candidate.ownershipProofVersion().get()));
    }
    if (candidate.canonicalHost().isPresent() && candidate.port().isPresent()
        && candidate.networkPolicyRef().isPresent() && candidate.networkPolicyVersion().isPresent()) {
      network = Optional.of(new NetworkRequest(candidate.tenantId(), candidate.canonicalHost().get(),
          candidate.port().getAsInt(), candidate.networkPolicyRef().get(), candidate.networkPolicyVersion().get()));
    }
    if (candidate.secretRef().isPresent() && candidate.secretVersion().isPresent()) {
      secret = Optional.of(new SecretRequest(candidate.tenantId(), candidate.secretRef().get(),
          candidate.secretVersion().get()));
    }
    return new TargetRequests(ownership, network, secret);
  }

  private static Channel ownerChannel(UnauthorisedApprovalRoute.Channel channel) {
    return switch (channel) {
      case PRIVATE_IM -> Channel.PRIVATE_IM;
      case PRIVATE_WEBHOOK -> Channel.PRIVATE_WEBHOOK;
    };
  }

  private static TargetPlan invalid(Reference reference) {
    return new TargetPlan(reference, Configuration.INVALID, emptyRequests());
  }

  private static TargetRequests emptyRequests() {
    return new TargetRequests(Optional.empty(), Optional.empty(), Optional.empty());
  }
}
