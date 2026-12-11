package com.gmweb.service;

import com.gmweb.security.BackgroundExecutionContext;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/** Suspends the caller, including resources left bound in afterCommit. */
@Service
public class LegacyApprovalRecipientResolver {
  private final LegacyApprovalRecipientReader reader;
  public LegacyApprovalRecipientResolver(LegacyApprovalRecipientReader reader) { this.reader = reader; }

  @Transactional(propagation = Propagation.NOT_SUPPORTED)
  public LegacyApprovalRecipients resolve(LegacyApprovalObservationResult observed) {
    if (observed == null || observed.observation() == null)
      return LegacyApprovalRecipients.closed(LegacyApprovalRecipients.Status.ANCHOR_INVALID);
    try (var ignored = new BackgroundExecutionContext(observed.observation().tenantId(), null, null, null)) {
      try { return reader.prepare(observed); }
      catch (RuntimeException failure) { return LegacyApprovalRecipients.closed(LegacyApprovalRecipients.Status.PREPARE_FAILED); }
    }
  }

  /** Internal T1 preparation seam; callers must still establish a trusted committed-event source. */
  @Transactional(propagation = Propagation.NOT_SUPPORTED)
  public LegacyApprovalRecipientReader.RoutePreparation prepareRoute(LegacyApprovalObservationResult observed) {
    if (observed == null)
      return LegacyApprovalRecipientReader.RoutePreparation.closed(LegacyApprovalRecipients.Status.ANCHOR_INVALID);
    if (observed.observation() == null)
      return LegacyApprovalRecipientReader.RoutePreparation.closed(
          observed.skip() == LegacyApprovalObservationResult.Skip.PRECONDITION_NOT_MET
              ? LegacyApprovalRecipients.Status.PRECONDITION_NOT_MET : LegacyApprovalRecipients.Status.ANCHOR_INVALID);
    try (var ignored = new BackgroundExecutionContext(observed.observation().tenantId(), null, null, null);
         var diagnostics = LegacyApprovalRecipientDiagnostics.open()) {
      return switch (reader.configuredDialect()) {
        case MYSQL -> reader.prepareRoute(observed);
        case H2 -> reader.prepareRouteH2(observed);
      };
    } catch (LegacyApprovalRecipientReader.PreparationFailure failure) {
      return failure.result();
    } catch (RuntimeException failure) {
      return LegacyApprovalRecipientReader.RoutePreparation.closed(LegacyApprovalRecipients.Status.PREPARE_FAILED);
    }
  }
}
