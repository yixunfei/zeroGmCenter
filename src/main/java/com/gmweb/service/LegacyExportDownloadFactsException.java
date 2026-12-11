package com.gmweb.service;

/** Local facts rejection; HTTP mapping belongs to the later download entrypoint slice. */
public final class LegacyExportDownloadFactsException extends RuntimeException {
  public enum Reason {
    DOWNLOAD_FACTS_REQUIRED,
    DOWNLOAD_FACTS_INVALID
  }

  private final Reason reason;

  LegacyExportDownloadFactsException(Reason reason) {
    super(reason.name());
    this.reason = reason;
  }

  public Reason reason() {
    return reason;
  }
}
