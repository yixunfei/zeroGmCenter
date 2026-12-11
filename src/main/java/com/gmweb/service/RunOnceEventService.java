package com.gmweb.service;

import com.gmweb.model.ScheduledRunOnceEvent;
import com.gmweb.repo.ScheduledRunOnceEventRepository;
import java.time.Instant;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * H08 D04: atomic first-occurrence decision for bounded one-shot run alarms (UNKNOWN-RESOLUTION /
 * AUDIT-NOTIFY). The durable decision is the unique-keyed marker row (tenant, run, action):
 * concurrent deciders linearize on the database constraint, so exactly one wins, and the winner's
 * audit fact commits in the same short transaction as the marker — the decision and its evidence
 * appear together or not at all. Notifications stay best-effort and are sent by the caller only
 * after this method returned true, outside the decision transaction.
 */
@Service
public class RunOnceEventService {
  private final ScheduledRunOnceEventRepository markers;
  private final AuditService audit;
  private final TransactionTemplate requiresNew;

  public RunOnceEventService(
      ScheduledRunOnceEventRepository markers, AuditService audit, PlatformTransactionManager txm) {
    this.markers = markers;
    this.audit = audit;
    this.requiresNew = new TransactionTemplate(txm);
    this.requiresNew.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
  }

  /**
   * Claims the one-shot event for (tenant, run, action) and records the audit fact atomically.
   * Returns false when any decider already committed the same claim; the exact-match unique key
   * is the decision boundary, so another run's event never suppresses this run's alarm and a
   * concurrent duplicate never double-fires it.
   */
  public boolean claim(long tenantId, long runId, String action, String detail) {
    ScheduledRunOnceEvent marker = new ScheduledRunOnceEvent();
    marker.setTenantId(tenantId);
    marker.setRunId(runId);
    marker.setAction(action);
    marker.setCreatedAt(Instant.now());
    DataIntegrityViolationException[] markerConflict = {null};
    try {
      return Boolean.TRUE.equals(requiresNew.execute(status -> {
        try {
          markers.saveAndFlush(marker);
        } catch (DataIntegrityViolationException failure) {
          if (RunOnceDuplicateClassifier.matches(failure)) markerConflict[0] = failure;
          throw failure;
        }
        audit.record(String.valueOf(tenantId), action, "scheduled-job-run:" + runId, detail);
        return true;
      }));
    } catch (DataIntegrityViolationException conflict) {
      if (markerConflict[0] == conflict && Boolean.TRUE.equals(requiresNew.execute(status ->
          markers.findByTenantIdAndRunId(tenantId, runId).stream()
              .anyMatch(row -> action.equals(row.getAction()))))) return false;
      throw conflict;
    }
  }
  /** Foundation only: the future observer owns factual and authorization validation. */
  public boolean claim(LegacyApprovalEvent event, Long gameId, Long environmentId) {
    java.util.Objects.requireNonNull(event, "event");
    if ((gameId != null && gameId <= 0) || (environmentId != null && environmentId <= 0))
      throw new IllegalArgumentException("invalid scope");
    String detail = event.auditJson();
    try (var context = new com.gmweb.security.BackgroundExecutionContext(
        event.tenantId(), gameId, environmentId, null)) {
      return claim(event.tenantId(), event.runId(), event.eventKind().name(), detail);
    }
  }

}
