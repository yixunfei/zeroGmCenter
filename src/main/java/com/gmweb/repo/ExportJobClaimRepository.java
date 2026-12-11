package com.gmweb.repo;

/** Small claim seam so Spring Data does not replace the native DB-clock implementation. */
public interface ExportJobClaimRepository {
  int claim(Long tenant, Long id, java.time.Instant now);
}
