package com.gmweb.service;

import static com.gmweb.service.LegacyApprovalObservationResult.Skip.*;

import com.gmweb.repo.LegacyApprovalObservationStore;
import com.gmweb.repo.LegacyApprovalObservationStore.Parent;
import com.gmweb.repo.LegacyExportApprovalReadStore;
import com.gmweb.repo.LegacyExportApprovalReadStore.AssociationRow;
import com.gmweb.repo.LegacyExportApprovalReadStore.RunRow;
import com.gmweb.repo.LegacyExportApprovalReadStore.ScheduleChildRow;
import com.gmweb.service.LegacyApprovalEvent.*;
import com.gmweb.service.LegacyApprovalObservation.Source;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/** A fresh, consistent JDBC snapshot; never reads JPA entities or changes business state. */
@Service
public class LegacyApprovalObservationReader {
  private final LegacyExportApprovalReadStore reads;
  private final LegacyApprovalObservationStore parents;
  public LegacyApprovalObservationReader(LegacyExportApprovalReadStore reads, LegacyApprovalObservationStore parents) {
    this.reads = reads; this.parents = parents;
  }

  private record Input(long tenant, LegacyApprovalHint.Kind kind, Long child, Long run, Long job,
      Long anchor, LegacyApprovalHint.Outcome outcome, Source source) {}

  @Transactional(propagation = Propagation.REQUIRES_NEW, readOnly = true, isolation = Isolation.REPEATABLE_READ)
  public LegacyApprovalObservationResult read(LegacyApprovalHint hint) {
    return prepare(new Input(hint.tenantId(), hint.kind(), hint.childId(), hint.runId(), hint.jobId(),
        hint.childAnchor(), hint.committedOutcome(), Source.COMMITTED_HINT));
  }

  @Transactional(propagation = Propagation.REQUIRES_NEW, readOnly = true, isolation = Isolation.REPEATABLE_READ)
  public LegacyApprovalObservationResult read(LegacyApprovalPendingObservation request) {
    return prepare(new Input(request.tenantId(), LegacyApprovalHint.Kind.APPROVAL_PENDING, null,
        request.runId(), request.jobId(), request.childAnchor(), null, Source.RECOVERY_CURRENT));
  }

  /** Recheck a previously observed anchor inside the caller's fresh read-only transaction. */
  @Transactional(propagation = Propagation.MANDATORY, readOnly = true)
  public LegacyApprovalObservationResult revalidate(LegacyApprovalObservationResult previous) {
    if (previous == null || previous.observation() == null) return skipAnchor();
    LegacyApprovalObservation o = previous.observation();
    try {
      if (o.source() == Source.RECOVERY_CURRENT) {
        if (o.eventKind() != Kind.APPROVAL_PENDING || o.exportId() == null) return skipAnchor();
        new LegacyApprovalPendingObservation(o.tenantId(), o.runId(), o.jobId(), o.exportId());
      } else {
        var kind = LegacyApprovalHint.Kind.valueOf(o.eventKind().name());
        if (kind == LegacyApprovalHint.Kind.APPROVAL_DECIDED || kind == LegacyApprovalHint.Kind.APPROVAL_EXPIRED
            || kind == LegacyApprovalHint.Kind.LATE_CHILD_TERMINAL) {
          if (o.exportId() == null) return skipAnchor();
          LegacyApprovalHint.child(o.tenantId(), o.exportId(), kind, o.committedOutcome());
        } else {
          new LegacyApprovalHint(o.tenantId(), kind, null, o.runId(), o.jobId(), o.exportId(),
              LegacyApprovalHint.Change.UPDATED_ONE, o.committedOutcome());
        }
      }
    } catch (IllegalArgumentException | NullPointerException invalid) { return skipAnchor(); }
    var checked = prepare(new Input(o.tenantId(), LegacyApprovalHint.Kind.valueOf(o.eventKind().name()),
        o.exportId(), o.runId(), o.jobId(), o.exportId(), o.committedOutcome(), o.source()));
    if (checked.observation() != null && !Objects.equals(previous.definitionContext(), checked.definitionContext()))
      return skipAnchor();
    return checked;
  }

  private LegacyApprovalObservationResult prepare(Input input) {
    AssociationRow association = input.child() == null ? null : association(input.tenant(), input.child());
    if (input.child() != null && !unique(association)) return skipAnchor();
    Long runId = input.run() != null ? input.run() : association.anchorId();
    Parent parent = parents.parent(input.tenant(), runId).orElse(null);
    if (!validParent(parent) || (input.job() != null && !input.job().equals(parent.jobId()))) return skipAnchor();
    if (input.run() != null && !Objects.equals(input.anchor(), parent.childId())) return skipAnchor();
    if (input.child() != null && !matches(association, parent, input.child())) return skipAnchor();

    if (parent.childId() == null) {
      if (input.kind() != LegacyApprovalHint.Kind.PARENT_UNKNOWN || parent.type() != null) return skipAnchor();
      if (!"UNKNOWN".equals(parent.status())) return skipCondition();
      return result(input, parent, null);
    }
    if (parent.childId() <= 0 || !"EXPORT".equals(parent.type())) return skipAnchor();
    if (association == null) association = association(input.tenant(), parent.childId());
    if (!matches(association, parent, parent.childId())) return skipAnchor();
    ScheduleChildRow child = reads.scheduleChild(input.tenant(), parent.childId()).orElse(null);
    if (!validChild(child)) return skipAnchor();
    if (!satisfies(input, parent, child)) return skipCondition();
    return result(input, parent, child);
  }

  private AssociationRow association(long tenant, long child) {
    List<AssociationRow> rows = reads.associations(tenant, List.of(child));
    if (rows.size() != 1 || rows.get(0).childId() != child) throw new IllegalStateException("association invariant");
    return rows.get(0);
  }

  private static boolean unique(AssociationRow a) {
    return a != null && a.count() == 1 && a.anchorId() != null && a.run() != null;
  }

  private static boolean matches(AssociationRow a, Parent p, long child) {
    if (!unique(a)) return false;
    RunRow r = a.run();
    return a.anchorId() == p.id() && r.id() == p.id() && Objects.equals(r.jobId(), p.jobId())
        && Objects.equals(r.status(), p.status()) && "EXPORT".equals(r.type()) && "EXPORT".equals(p.type())
        && Objects.equals(r.childId(), child) && Objects.equals(p.childId(), child)
        && Objects.equals(r.foundJobId(), p.foundJobId()) && "EXPORT".equals(r.taskType());
  }

  private static boolean validParent(Parent p) {
    if (p == null || p.jobId() == null || p.jobId() <= 0 || !p.jobId().equals(p.foundJobId())
        || !"EXPORT".equals(p.taskType()) || p.status() == null) return false;
    try { LegacyApprovalEvent.Parent.valueOf(p.status()); return true; }
    catch (IllegalArgumentException e) { return false; }
  }

  private static boolean validChild(ScheduleChildRow c) {
    if (c == null || c.createdAt() == null || c.status() == null || c.approvalState() == null) return false;
    try { Child.valueOf(c.status()); Approval.valueOf(c.approvalState()); }
    catch (IllegalArgumentException e) { return false; }
    return switch (c.status()) {
      case "PENDING_APPROVAL" -> "PENDING".equals(c.approvalState());
      case "REJECTED" -> Set.of("REJECTED", "EXPIRED").contains(c.approvalState());
      case "PENDING", "RUNNING", "SUCCEEDED", "FAILED", "EXPIRED" ->
          Set.of("APPROVED", "NOT_REQUIRED").contains(c.approvalState());
      default -> false;
    };
  }

  private static boolean satisfies(Input i, Parent p, ScheduleChildRow c) {
    return switch (i.kind()) {
      case APPROVAL_PENDING -> "SUBMITTED".equals(p.status()) && !p.cancelRequested()
          && "PENDING_APPROVAL".equals(c.status()) && "PENDING".equals(c.approvalState());
      case APPROVAL_DECIDED -> i.outcome() == LegacyApprovalHint.Outcome.APPROVED
          ? "APPROVED".equals(c.approvalState()) && Set.of("PENDING", "RUNNING", "SUCCEEDED", "FAILED").contains(c.status())
          : "REJECTED".equals(c.status()) && "REJECTED".equals(c.approvalState());
      case APPROVAL_EXPIRED -> "REJECTED".equals(c.status()) && "EXPIRED".equals(c.approvalState());
      case PARENT_UNKNOWN -> "UNKNOWN".equals(p.status());
      case LATE_CHILD_TERMINAL -> "UNKNOWN".equals(p.status())
          && Set.of("SUCCEEDED", "FAILED", "REJECTED", "EXPIRED").contains(c.status());
      case MANUAL_RESOLVED -> p.status().equals(i.outcome().name()) &&
          (i.outcome() == LegacyApprovalHint.Outcome.SUCCEEDED ? "SUCCEEDED".equals(c.status())
              : Set.of("FAILED", "REJECTED", "EXPIRED").contains(c.status()));
    };
  }

  private static LegacyApprovalObservationResult result(Input i, Parent p, ScheduleChildRow c) {
    Kind kind = Kind.valueOf(i.kind().name());
    Entry entry = c == null ? Entry.HISTORY : switch (kind) {
      case APPROVAL_PENDING, APPROVAL_DECIDED, APPROVAL_EXPIRED -> Entry.ITEM;
      default -> Entry.RUN_APPROVAL;
    };
    var observation = new LegacyApprovalObservation(i.tenant(), p.jobId(), p.id(), c == null ? null : c.id(),
        kind, i.outcome(), i.source(), LegacyApprovalEvent.Parent.valueOf(p.status()),
        c == null ? Child.UNAVAILABLE : Child.valueOf(c.status()),
        c == null ? Approval.UNAVAILABLE : Approval.valueOf(c.approvalState()), Instant.now(),
        "UNKNOWN".equals(p.status()), entry);
    return LegacyApprovalObservationResult.observed(observation, p.gameId(), p.environmentId());
  }

  private static LegacyApprovalObservationResult skipAnchor() { return LegacyApprovalObservationResult.skipped(ANCHOR_INVALID); }
  private static LegacyApprovalObservationResult skipCondition() { return LegacyApprovalObservationResult.skipped(PRECONDITION_NOT_MET); }
}
