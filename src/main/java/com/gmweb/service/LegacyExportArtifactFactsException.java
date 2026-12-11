package com.gmweb.service;

/**
 * Controlled rejection of an artifact-facts value or of a stored facts payload.
 *
 * <p>Messages are stable reason codes plus a field name. They never contain payload bytes or field
 * values, so a caller may log the message without leaking export content or request parameters.
 */
public class LegacyExportArtifactFactsException extends IllegalArgumentException {
  public LegacyExportArtifactFactsException(String reason) {
    super(reason);
  }
}
