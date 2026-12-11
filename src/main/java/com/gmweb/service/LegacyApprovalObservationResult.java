package com.gmweb.service;

/** Internal context is separate from the externally usable business whitelist. */
public record LegacyApprovalObservationResult(LegacyApprovalObservation observation,
    DefinitionContext definitionContext, Skip skip) {
  public enum Skip { ANCHOR_INVALID, PRECONDITION_NOT_MET }
  public record DefinitionContext(Long gameId, Long environmentId) {}
  public LegacyApprovalObservationResult {
    if ((observation == null) == (skip == null) || (observation == null) != (definitionContext == null))
      throw new IllegalArgumentException("invalid observation result");
  }
  static LegacyApprovalObservationResult observed(LegacyApprovalObservation value, Long game, Long environment) {
    return new LegacyApprovalObservationResult(value, new DefinitionContext(game, environment), null);
  }
  static LegacyApprovalObservationResult skipped(Skip reason) {
    return new LegacyApprovalObservationResult(null, null, java.util.Objects.requireNonNull(reason));
  }
}
