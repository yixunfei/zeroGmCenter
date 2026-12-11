package com.gmweb.service;

/**
 * Explicit scope of one artifact or generation run.
 *
 * <p>Generation passes the three values persisted on the export job; a future download check
 * passes the scope captured with the artifact. The predicate never reads thread context or
 * request headers, so the two call sites cannot silently diverge.
 */
public record LegacyArtifactScope(Long gameId, Long environmentId, Long zoneId) {}
