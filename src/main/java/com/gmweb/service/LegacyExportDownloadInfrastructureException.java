package com.gmweb.service;

/**
 * Boundary wrapper for an infrastructure failure inside the legacy download path.
 *
 * <p>Only failures that are not an approved policy/facts/state rejection are wrapped; the cause is
 * retained for logs, while the message never carries SQL, credentials, object keys or field names.
 * The HTTP entrypoint maps this type to 500 {@code INTERNAL_ERROR} so a store/audit failure is not
 * mistaken for the global {@code IllegalStateException} 409 or for a policy denial.
 */
public final class LegacyExportDownloadInfrastructureException extends RuntimeException {
  public LegacyExportDownloadInfrastructureException(Throwable cause) {
    super("Legacy download infrastructure failure", cause);
  }
}
