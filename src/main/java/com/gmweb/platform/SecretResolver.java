package com.gmweb.platform;

/**
 * Resolves a secret reference into its value at execution time (roadmap OPS-001).
 *
 * <p>Implementations are selected by the `provider` column on a secret reference, so a
 * tenant can move from environment variables to a vault without changing any resource
 * definition. Resolved values are never written to logs, audit records or API responses.
 */
public interface SecretResolver {
  String provider();

  /** Returns the secret value, or throws when the reference cannot be resolved. */
  String resolve(String reference);
}
