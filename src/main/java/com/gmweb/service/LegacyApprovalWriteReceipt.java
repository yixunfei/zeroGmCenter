package com.gmweb.service;

/** Only the listed write owners can construct their private final receipt implementations. */
sealed abstract class LegacyApprovalWriteReceipt extends LegacyApprovalSourcePermit
    permits ExportJobService.ApprovedReceipt, ExportJobService.RejectedReceipt,
        ExportJobService.RejectedTerminalReceipt, LegacyExportApprovalExpiryService.ExpiredReceipt,
        LegacyExportApprovalExpiryService.ExpiredTerminalReceipt,
        LegacyExportArtifactCompletionService.CompletedReceipt, LegacyExportFailureService.FailedReceipt,
        LegacyApprovalParentWriteService.PendingReceipt, LegacyApprovalParentWriteService.UnknownReceipt,
        ScheduledUnknownResolveService.SucceededReceipt, ScheduledUnknownResolveService.FailedReceipt {
  LegacyApprovalWriteReceipt(long tenant, Long job, Long run, Long child,
      LegacyApprovalHint.Kind kind, LegacyApprovalHint.Outcome outcome) {
    super(new Value(Source.COMMITTED_HINT, tenant, job, run, child, kind, outcome));
  }
}
