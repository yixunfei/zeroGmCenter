package com.gmweb.service;

import static com.gmweb.service.PreparedApprovalValueChecks.require;

import com.gmweb.approvaltarget.config.ApprovalConfigValues.Present;
import com.gmweb.approvaltarget.owner.ApprovalOwnerSnapshot.Kind;
import com.gmweb.approvaltarget.owner.ApprovalOwnerValues.*;
import com.gmweb.service.LegacyApprovalRecipientReader.RoutePreparation;
import com.gmweb.service.PreparedApprovalEvent.ScopedOwnerSource;
import com.gmweb.service.PreparedApprovalEvent.TargetInput;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;

/** Array-free local values. Only the coordinator can attach these values to a trusted result. */
final class LegacyApprovalT1Plan {
  private final LegacyApprovalObservation observation;
  private final UnauthorisedApprovalRoute.Snapshot route;
  private final PreparedApprovalTargetConfig config;
  private final Map<Kind, ScopedOwnerSource> sources;
  private final List<Target> targets;

  private LegacyApprovalT1Plan(PreparedApprovalEvent event, List<Target> targets) {
    observation = event.observation();
    route = event.route();
    config = event.config();
    sources = Map.copyOf(event.sources());
    this.targets = List.copyOf(targets);
  }

  static LegacyApprovalT1Plan copy(RoutePreparation route, ApprovalConfigLocalReader.Completed read) {
    var config = ApprovalConfigPreparedMapper.toPrepared(((Present) read.fact()).binding());
    var source = read.source();
    var sources = new ArrayList<ScopedOwnerSource>();
    sources.add(source(source.kind(), source.tenantId(), source.scopeId(), source.sourceId(),
        source.epoch(), source.semanticGeneration(), source.digest()));
    read.owners().sources().forEach((kind, owner) -> {
      require(kind == owner.kind());
      sources.add(source(kind, owner.tenantId(), owner.scopeId(), owner.sourceId(),
          owner.epoch(), owner.semanticGeneration(), owner.digest()));
    });

    var inputs = new ArrayList<TargetInput>();
    var copies = read.owners().targets();
    for (int i = 0; i < read.targets().size(); i++) {
      var target = read.targets().get(i);
      var copy = copies.get(i);
      var ownership = copy.ownershipBinding().orElseThrow();
      var network = copy.networkBinding().orElseThrow();
      var secret = copy.secretBinding().orElseThrow();
      require(ownership.request().equals(target.requests().ownership().orElseThrow())
          && network.request().equals(target.requests().network().orElseThrow())
          && secret.matchesExpectedVersion(target.requests().secret().orElseThrow()));
      inputs.add(TargetInput.of(target.reference(), route.authorizedReferences().get(i).businessIncarnation(),
          config.candidates().get(target.reference().binding().targetRef()), ownership, network, secret));
    }
    var event = PreparedApprovalEvent.structurallyChecked(route, config, sources, inputs);
    var targets = new ArrayList<Target>();
    for (int i = 0; i < event.targets().size(); i++) {
      var target = event.targets().get(i);
      var table = copies.get(i).addressTable().orElseThrow();
      var request = read.targets().get(i).requests().secret().orElseThrow();
      targets.add(new Target(target.reference(), target.userIncarnation(), target.relativeEntry(), target.candidate(),
          target.ownership(), Network.copy(target.network(), table), request, target.secret()));
    }
    return new LegacyApprovalT1Plan(event, targets);
  }

  private static ScopedOwnerSource source(Kind kind, long tenant, String scope, String id, String epoch,
      long generation, String digest) {
    return ScopedOwnerSource.structurallyChecked(tenant,
        PreparedApprovalOwnerSource.structurallyChecked(kind, id, scope, epoch, generation, digest));
  }

  LegacyApprovalObservation observation() { return observation; }
  UnauthorisedApprovalRoute.Snapshot route() { return route; }
  PreparedApprovalTargetConfig config() { return config; }
  Map<Kind, ScopedOwnerSource> sources() { return sources; }
  List<Target> targets() { return targets; }
  @Override public String toString() { return "LegacyApprovalT1Plan"; }

  record Target(LegacyApprovalRecipients.Reference reference, String businessIncarnation, String relativeEntry,
      UnverifiedApprovalTarget.Candidate candidate, OwnershipBinding ownership, Network network,
      SecretRequest secretRequest, SecretBinding secret) {
    @Override public String toString() { return "Target"; }
  }

  record Network(NetworkRequest request, List<Prefix> approvedCidrs, String tableRef, String addressTableVersion,
      String digest, NetworkState state, Table table) {
    Network { approvedCidrs = List.copyOf(approvedCidrs); }

    private static Network copy(NetworkBinding binding, AddressTable table) {
      var hex = HexFormat.of();
      String bindingDigest = hex.formatHex(binding.addressTableDigest());
      String tableDigest = hex.formatHex(table.digest());
      require(binding.addressTableVersion().equals(table.version()) && bindingDigest.equals(tableDigest));
      var prefixes = table.prefixes().stream()
          .map(entry -> new Classification(Prefix.copy(entry.prefix()), entry.classification())).toList();
      return new Network(binding.request(), binding.approvedCidrs().stream().map(Prefix::copy).toList(),
          binding.tableRef(), binding.addressTableVersion(), bindingDigest, binding.state(),
          new Table(table.version(), tableDigest, prefixes));
    }

    @Override public String toString() { return "Network"; }
  }

  record Table(String version, String digest, List<Classification> prefixes) {
    Table { prefixes = List.copyOf(prefixes); }
    @Override public String toString() { return "Table"; }
  }

  record Classification(Prefix prefix, AddressClass classification) {
    @Override public String toString() { return "Classification"; }
  }

  record Prefix(String networkHex, int bits) {
    private static Prefix copy(Cidr cidr) {
      return new Prefix(HexFormat.of().formatHex(cidr.network()), cidr.bits());
    }
    @Override public String toString() { return "Prefix"; }
  }
}
