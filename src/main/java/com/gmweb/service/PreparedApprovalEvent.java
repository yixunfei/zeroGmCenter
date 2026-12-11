package com.gmweb.service;

import com.gmweb.approvaltarget.owner.ApprovalOwnerSnapshot.Kind;
import com.gmweb.approvaltarget.owner.ApprovalOwnerValues.*;
import com.gmweb.service.LegacyApprovalRecipientReader.RoutePreparation;
import com.gmweb.service.LegacyApprovalRecipients.Reference;
import com.gmweb.service.UnauthorisedApprovalRoute.Binding;
import com.gmweb.service.UnverifiedApprovalTarget.Candidate;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

import static com.gmweb.service.PreparedApprovalValueChecks.*;

/** Bounded T1-shaped data only. It is neither a trusted preparation nor a send capability. */
final class PreparedApprovalEvent {
  private final LegacyApprovalObservation observation;
  private final UnauthorisedApprovalRoute.Snapshot route;
  private final PreparedApprovalTargetConfig config;
  private final Map<Kind, ScopedOwnerSource> sources;
  private final List<PreparedTarget> targets;

  private PreparedApprovalEvent(LegacyApprovalObservation observation, UnauthorisedApprovalRoute.Snapshot route,
      PreparedApprovalTargetConfig config, Map<Kind, ScopedOwnerSource> sources,
      List<PreparedTarget> targets) {
    this.observation = observation;
    this.route = route;
    this.config = config;
    this.sources = sources;
    this.targets = targets;
  }

  /**
   * Checks structure and links only. Future T1 must first perform trusted reads, finishRead,
   * and decision reduction; values supplied here never establish source or currentness.
   */
  static PreparedApprovalEvent structurallyChecked(RoutePreparation preparation,
      PreparedApprovalTargetConfig config, List<ScopedOwnerSource> sources, List<TargetInput> inputs) {
    try {
      require(preparation != null && preparation.recipients() != null);
      var recipients = preparation.recipients();
      var observation = recipients.observation();
      var route = preparation.routeSnapshot();
      validateRoute(recipients, observation, route);
      require(config != null && config.tenantId() == observation.tenantId() && config.enabled());
      Map<Kind, ScopedOwnerSource> checkedSources = validateSources(observation.tenantId(), sources);
      List<PreparedTarget> checkedTargets = validateTargets(observation, route, recipients.references(), config, inputs);
      return new PreparedApprovalEvent(observation, route, config, checkedSources, checkedTargets);
    } catch (RuntimeException ignored) {
      throw new PreparedApprovalValuesException();
    }
  }

  static void validateRoute(LegacyApprovalRecipients recipients, LegacyApprovalObservation observation,
      UnauthorisedApprovalRoute.Snapshot route) {
    require(observation != null && route != null && recipients.status() == LegacyApprovalRecipients.Status.ELIGIBLE);
    require(route.tenantId() == observation.tenantId() && route.globalEnabled() && route.tenantEnabled()
        && route.status() == UnauthorisedApprovalRoute.Status.CANDIDATES
        && route.error() == UnauthorisedApprovalRoute.Error.NONE);
    require(routeRevision(route.revision()) && sha256(route.contentVersion())
        && Objects.equals(route.revision(), recipients.revision())
        && Objects.equals(route.contentVersion(), recipients.contentVersion())
        && recipients.globalEnabled() && recipients.tenantEnabled());
    require(!route.bindings().isEmpty() && route.bindings().size() <= 100
        && !recipients.references().isEmpty() && recipients.references().size() <= 100);
    Set<Long> users = new HashSet<>();
    Set<String> refs = new HashSet<>();
    for (Binding b : route.bindings()) {
      require(b != null && b.tenantId() == route.tenantId() && b.userId() > 0 && b.channel() != null
          && routeRef(b.targetRef()) && users.add(b.userId()) && refs.add(b.targetRef()));
    }
    Set<Reference> unique = new HashSet<>();
    Set<Long> recipientUsers = new HashSet<>();
    for (Reference r : recipients.references()) {
      require(r != null && r.tenantId() == route.tenantId() && route.bindings().contains(r.binding())
          && r.userId() == r.binding().userId() && !r.groups().isEmpty() && unique.add(r)
          && recipientUsers.add(r.userId()));
      for (Object group : r.groups()) require(group instanceof LegacyApprovalRecipients.Group);
      observation.readEntry(r.entry());
    }
  }

  private static Map<Kind, ScopedOwnerSource> validateSources(long tenant, List<ScopedOwnerSource> sources) {
    require(sources != null && sources.size() == Kind.values().length);
    Map<Kind, ScopedOwnerSource> copy = new EnumMap<>(Kind.class);
    for (ScopedOwnerSource source : sources) {
      require(source != null && source.tenantId == tenant && copy.put(source.source.kind(), source) == null);
    }
    require(copy.keySet().containsAll(Set.of(Kind.CONFIG, Kind.OWNERSHIP, Kind.NETWORK, Kind.SECRET)));
    return Map.copyOf(copy);
  }

  private static List<PreparedTarget> validateTargets(LegacyApprovalObservation observation,
      UnauthorisedApprovalRoute.Snapshot route, List<Reference> references,
      PreparedApprovalTargetConfig config, List<TargetInput> inputs) {
    require(inputs != null && inputs.size() >= 1 && inputs.size() <= 100 && inputs.size() == references.size());
    Set<Reference> remaining = new HashSet<>(references);
    Set<String> recipientIdentities = new HashSet<>();
    List<PreparedTarget> result = new ArrayList<>(inputs.size());
    for (TargetInput input : inputs) {
      require(result.size() < 100 && input != null && input.reference != null
          && remaining.remove(input.reference) && text(input.userIncarnation, 256));
      Candidate selected = config.candidates().get(input.reference.binding().targetRef());
      require(selected != null && selected.equals(input.candidate));
      validateBinding(route.tenantId(), input.reference, selected, input.ownership, input.network, input.secret);
      require(recipientIdentities.add(input.ownership.stableRecipientId()));
      result.add(new PreparedTarget(input.reference, input.userIncarnation,
          observation.readEntry(input.reference.entry()), selected, input.ownership, input.network, input.secret));
    }
    require(remaining.isEmpty());
    return List.copyOf(result);
  }

  private static void validateBinding(long tenant, Reference ref, Candidate c, OwnershipBinding ownership,
      NetworkBinding network, SecretBinding secret) {
    Binding b = ref.binding();
    require(c.hasSameIdentity(tenant, ref.userId(), b.targetRef(), b.channel().name()));
    require(ownership != null && ownership.state() == OwnershipState.ACTIVE);
    OwnershipRequest o = ownership.request();
    require(o.tenantId() == tenant && o.userId() == ref.userId() && o.targetRef().equals(c.targetRef())
        && o.channel().name().equals(c.channel()) && o.canonicalEndpoint().equals(c.canonicalEndpoint())
        && o.proofRef().equals(c.ownershipProofRef()) && o.expectedVersion().equals(c.ownershipProofVersion()));
    networkShape(network);
    NetworkRequest n = network.request();
    require(network.state() == NetworkState.APPROVED && n.tenantId() == tenant
        && n.canonicalHost().equals(c.canonicalHost()) && n.port() == c.port()
        && n.policyRef().equals(c.networkPolicyRef()) && n.expectedVersion().equals(c.networkPolicyVersion()));
    require(secret != null && secret.state() == SecretState.ACTIVE
        && secret.exactVersionCapability() == ExactVersionCapability.IMMUTABLE_EXACT
        && secret.matchesExpectedVersion(new SecretRequest(tenant, c.secretRef(), c.secretVersion())));
  }

  LegacyApprovalObservation observation() { return observation; }
  UnauthorisedApprovalRoute.Snapshot route() { return route; }
  PreparedApprovalTargetConfig config() { return config; }
  Map<Kind, ScopedOwnerSource> sources() { return sources; }
  List<PreparedTarget> targets() { return targets; }

  @Override public boolean equals(Object other) {
    if (!(other instanceof PreparedApprovalEvent that)) return false;
    return observation.equals(that.observation) && route.equals(that.route) && config.equals(that.config)
        && sources.equals(that.sources) && targets.equals(that.targets);
  }
  @Override public int hashCode() { return Objects.hash(observation, route, config, sources, targets); }
  @Override public String toString() { return "PreparedApprovalEvent"; }

  /** Claimed tenant association is data only; a future trusted read must establish it. */
  static final class ScopedOwnerSource {
    private final long tenantId;
    private final PreparedApprovalOwnerSource source;

    private ScopedOwnerSource(long tenantId, PreparedApprovalOwnerSource source) {
      this.tenantId = tenantId;
      this.source = source;
    }
    static ScopedOwnerSource structurallyChecked(long tenantId, PreparedApprovalOwnerSource source) {
      require(tenantId > 0 && source != null);
      return new ScopedOwnerSource(tenantId, source);
    }
    long tenantId() { return tenantId; }
    PreparedApprovalOwnerSource source() { return source; }
    @Override public boolean equals(Object other) {
      return other instanceof ScopedOwnerSource that && tenantId == that.tenantId && source.equals(that.source);
    }
    @Override public int hashCode() { return Objects.hash(tenantId, source); }
    @Override public String toString() { return "PreparedApprovalEvent.ScopedOwnerSource"; }
  }

  /** Untrusted input bundle, not a partially prepared target. */
  static final class TargetInput {
    private final Reference reference;
    private final String userIncarnation;
    private final Candidate candidate;
    private final OwnershipBinding ownership;
    private final NetworkBinding network;
    private final SecretBinding secret;

    private TargetInput(Reference reference, String userIncarnation, Candidate candidate,
        OwnershipBinding ownership, NetworkBinding network, SecretBinding secret) {
      this.reference = reference; this.userIncarnation = userIncarnation; this.candidate = candidate;
      this.ownership = ownership; this.network = network; this.secret = secret;
    }
    static TargetInput of(Reference reference, String userIncarnation, Candidate candidate,
        OwnershipBinding ownership, NetworkBinding network, SecretBinding secret) {
      return new TargetInput(reference, userIncarnation, candidate, ownership, network, secret);
    }
    @Override public String toString() { return "PreparedApprovalEvent.TargetInput"; }
  }

  static final class PreparedTarget {
    private final Reference reference;
    private final String userIncarnation, relativeEntry;
    private final Candidate candidate;
    private final OwnershipBinding ownership;
    private final NetworkBinding network;
    private final SecretBinding secret;

    private PreparedTarget(Reference reference, String userIncarnation, String relativeEntry, Candidate candidate,
        OwnershipBinding ownership, NetworkBinding network, SecretBinding secret) {
      this.reference = reference; this.userIncarnation = userIncarnation; this.relativeEntry = relativeEntry;
      this.candidate = candidate; this.ownership = ownership; this.network = network; this.secret = secret;
    }
    Reference reference() { return reference; }
    String userIncarnation() { return userIncarnation; }
    String relativeEntry() { return relativeEntry; }
    Candidate candidate() { return candidate; }
    OwnershipBinding ownership() { return ownership; }
    NetworkBinding network() { return network; }
    SecretBinding secret() { return secret; }

    @Override public boolean equals(Object other) {
      if (!(other instanceof PreparedTarget that)) return false;
      return reference.equals(that.reference) && userIncarnation.equals(that.userIncarnation)
          && relativeEntry.equals(that.relativeEntry) && candidate.equals(that.candidate)
          && ownership.equals(that.ownership) && network.equals(that.network) && secret.equals(that.secret);
    }
    @Override public int hashCode() {
      return 31 * Objects.hash(reference, userIncarnation, relativeEntry, candidate, ownership, secret)
          + network.hashCode();
    }
    @Override public String toString() { return "PreparedApprovalEvent.PreparedTarget"; }
  }
}
