package com.gmweb.service;

/**
 * Result of one export execution together with the exact definition value that produced it.
 *
 * <p>The receipt never re-resolves the definition: callers that persist facts or build artifacts
 * must read the definition from here, not from the repository.
 */
public record ResolvedQueryPage(ResolvedDefinition definition, QueryEngineService.QueryPage page) {}
