package com.gmweb.service;

import static com.gmweb.service.PreparedApprovalValueChecks.require;

import com.gmweb.approvaltarget.config.ApprovalConfigValues.Present;
import com.gmweb.identity.store.BusinessUserIdentityReader;
import com.gmweb.service.LegacyApprovalRecipientReader.RoutePreparation;
import com.gmweb.service.LegacyApprovalSourcePermit.Value;
import java.util.List;
import java.util.Objects;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** Synchronous local preparation for a live, dispatcher-owned source invocation. */
@Component
final class LegacyApprovalT1Coordinator {
  enum Status {
    ANCHOR_INVALID, PRECONDITION_NOT_MET, PREPARE_FAILED, DISABLED, NO_ROUTE, NO_RECIPIENT, ROUTE_INVALID, READY
  }

  static final class Result {
    private final Status status;
    private final LegacyApprovalT1Plan plan;

    private Result(Status status, LegacyApprovalT1Plan plan) {
      this.status = status;
      this.plan = plan;
    }
    Status status() { return status; }
    LegacyApprovalT1Plan plan() { return plan; }
    @Override public String toString() { return "LegacyApprovalT1Result"; }
  }

  private final LegacyApprovalEventObserver observer;
  private final LegacyApprovalRecipientResolver resolver;
  private final ApprovalConfigLocalReader config;

  @Autowired
  LegacyApprovalT1Coordinator(LegacyApprovalEventObserver observer, LegacyApprovalRecipientResolver resolver) {
    this(observer, resolver, new ApprovalConfigLocalReader());
  }

  LegacyApprovalT1Coordinator(LegacyApprovalEventObserver observer, LegacyApprovalRecipientResolver resolver,
      ApprovalConfigLocalReader config) {
    this.observer = observer;
    this.resolver = resolver;
    this.config = config;
  }

  Result prepare(LegacyApprovalSourcePermit permit) {
    try {
      require(!TransactionSynchronizationManager.isActualTransactionActive());
      return permit.consumeAndApply(this::prepareSource);
    } catch (RuntimeException ignored) {
      LegacyApprovalSourceDispatcher.failed();
      return closed(Status.PREPARE_FAILED);
    }
  }

  private Result prepareSource(Value source) {
    var observed = observe(source);
    var first = observed.observation();
    if (first == null) return closed(Status.valueOf(observed.skip().name()));
    require(matchesSource(source, first));

    var route = resolver.prepareRoute(observed);
    var checked = route.recipients().observation();
    if (checked != null) require(sameEvent(first, checked));
    else require(switch (route.status()) {
      case ANCHOR_INVALID, PRECONDITION_NOT_MET, PREPARE_FAILED -> true;
      default -> false;
    });
    if (route.status() != LegacyApprovalRecipients.Status.ELIGIBLE)
      return closed(Status.valueOf(route.status().name()));

    var references = eligibleReferences(route);
    var read = config.read(source.tenantId(), references);
    if (read instanceof ApprovalConfigLocalReader.Completed completed) {
      require(completed.source().tenantId() == source.tenantId() && completed.targets().size() == references.size());
      for (int i = 0; i < references.size(); i++)
        require(completed.targets().get(i).reference() == references.get(i));
    }
    return switch (ApprovalConfigLocalAssessment.assess(read)) {
      case PREPARE_FAILED -> closed(Status.PREPARE_FAILED);
      case ROUTE_INVALID -> closed(Status.ROUTE_INVALID);
      case READ_DISABLED -> {
        var disabled = (ApprovalConfigLocalReader.ReadDisabled) read;
        require(disabled.source().tenantId() == source.tenantId()
            && disabled.fact().binding().tenantId() == source.tenantId() && !disabled.fact().binding().enabled());
        yield closed(Status.DISABLED);
      }
      case ALL_VALID -> {
        var completed = (ApprovalConfigLocalReader.Completed) read;
        require(completed.fact() instanceof Present);
        yield new Result(Status.READY, LegacyApprovalT1Plan.copy(route, completed));
      }
    };
  }

  private LegacyApprovalObservationResult observe(Value source) {
    return switch (source.source()) {
      case RECOVERY_CURRENT -> observer.observe(new LegacyApprovalPendingObservation(
          source.tenantId(), source.runId(), source.jobId(), source.childId()));
      case COMMITTED_HINT -> observer.observe(source.runId() == null
          ? LegacyApprovalHint.child(source.tenantId(), source.childId(), source.kind(), source.outcome())
          : new LegacyApprovalHint(source.tenantId(), source.kind(), null, source.runId(), source.jobId(),
              source.childId(), LegacyApprovalHint.Change.UPDATED_ONE, source.outcome()));
    };
  }

  private static boolean matchesSource(Value s, LegacyApprovalObservation o) {
    return o.tenantId() == s.tenantId() && Objects.equals(o.exportId(), s.childId())
        && (s.runId() == null || (Objects.equals(o.runId(), s.runId()) && Objects.equals(o.jobId(), s.jobId())))
        && o.source().name().equals(s.source().name()) && o.eventKind().name().equals(s.kind().name())
        && o.committedOutcome() == s.outcome();
  }

  private static boolean sameEvent(LegacyApprovalObservation a, LegacyApprovalObservation b) {
    return a.tenantId() == b.tenantId() && a.jobId() == b.jobId() && a.runId() == b.runId()
        && Objects.equals(a.exportId(), b.exportId()) && a.source() == b.source()
        && a.eventKind() == b.eventKind() && a.committedOutcome() == b.committedOutcome();
  }

  private static List<LegacyApprovalRecipients.Reference> eligibleReferences(RoutePreparation route) {
    var recipients = route.recipients();
    var snapshot = route.routeSnapshot();
    PreparedApprovalEvent.validateRoute(recipients, recipients.observation(), snapshot);
    var references = recipients.references();
    var authorized = route.authorizedReferences();
    require(authorized.size() == references.size());
    for (int i = 0; i < references.size(); i++) {
      var r = references.get(i);
      var a = authorized.get(i);
      require(a.reference() == r && a.tenantId() == r.tenantId() && a.userId() == r.userId()
          && BusinessUserIdentityReader.valid(a.businessIncarnation())
          && snapshot.bindings().stream().anyMatch(binding -> binding == r.binding()));
    }
    return references;
  }

  private static Result closed(Status status) { return new Result(status, null); }
}
