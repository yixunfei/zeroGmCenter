package com.gmweb.service;

import com.gmweb.security.BackgroundExecutionContext;
import java.util.Objects;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/** Explicit proxy boundary also suspends resources still bound during afterCommit. */
@Service
public class LegacyApprovalEventObserver {
  private final LegacyApprovalObservationReader reader;
  public LegacyApprovalEventObserver(LegacyApprovalObservationReader reader) { this.reader = reader; }

  @Transactional(propagation = Propagation.NOT_SUPPORTED)
  public LegacyApprovalObservationResult observe(LegacyApprovalHint hint) {
    Objects.requireNonNull(hint);
    try (var ignored = new BackgroundExecutionContext(hint.tenantId(), null, null, null)) {
      try { return reader.read(hint); }
      catch (RuntimeException failure) { throw new LegacyApprovalObservationException(); }
    }
  }

  @Transactional(propagation = Propagation.NOT_SUPPORTED)
  public LegacyApprovalObservationResult observe(LegacyApprovalPendingObservation request) {
    Objects.requireNonNull(request);
    try (var ignored = new BackgroundExecutionContext(request.tenantId(), null, null, null)) {
      try { return reader.read(request); }
      catch (RuntimeException failure) { throw new LegacyApprovalObservationException(); }
    }
  }
}
