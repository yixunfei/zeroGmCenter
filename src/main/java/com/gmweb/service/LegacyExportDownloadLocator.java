package com.gmweb.service;

/** Tenant is supplied separately; a token locates a row and grants no authority. */
public sealed interface LegacyExportDownloadLocator {
  record ById(long jobId) implements LegacyExportDownloadLocator {
    public ById {
      if (jobId <= 0) throw new IllegalArgumentException("Invalid download locator");
    }
    @Override public String toString() { return "ById[redacted]"; }
  }

  record ByToken(String token) implements LegacyExportDownloadLocator {
    public ByToken {
      if (token == null || token.isBlank())
        throw new IllegalArgumentException("Invalid download locator");
    }
    @Override public String toString() { return "ByToken[redacted]"; }
  }
}
