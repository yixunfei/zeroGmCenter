package com.gmweb.service;

/**
 * Local rejection of the legacy download policy review; HTTP mapping belongs to the later
 * download entrypoint slice.
 *
 * <p>The three reasons are deliberately narrow: a current definition/scope/permission mismatch, a
 * current definition that cannot be interpreted, and a captured rendering rule that no longer
 * matches the current one. Infrastructure failures are never converted into one of them.
 */
public final class LegacyExportDownloadPolicyException extends RuntimeException {
  public enum Reason {
    DOWNLOAD_REVALIDATION_DENIED,
    DOWNLOAD_DEFINITION_INVALID,
    DOWNLOAD_REGENERATION_REQUIRED
  }

  private final Reason reason;

  LegacyExportDownloadPolicyException(Reason reason) {
    super(reason.name());
    this.reason = reason;
  }

  public Reason reason() {
    return reason;
  }
}
