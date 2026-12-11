package com.gmweb.service;

import com.gmweb.model.QueryDefinition;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Objects;

/**
 * Immutable value snapshot of one query definition, captured once for an export run.
 *
 * <p>The snapshot is the only definition input of the generation pipeline: pre-checks, scope,
 * field selection, execution and the returned receipt all consume this value. Later edits to the
 * JPA entity only affect the next resolution. {@code specSha256} hashes the original
 * {@code definitionJson} bytes and is never recomputed from a re-serialized document.
 */
public record ResolvedDefinition(
    long id,
    long tenantId,
    long version,
    String queryKey,
    QuerySourceKind sourceKind,
    String sourceRef,
    String status,
    boolean exportAllowed,
    String allowedGameIds,
    String allowedEnvironmentIds,
    String allowedZoneIds,
    String definitionJson,
    String specSha256) {

  public ResolvedDefinition {
    Objects.requireNonNull(queryKey, "queryKey is required");
    Objects.requireNonNull(sourceKind, "sourceKind is required");
    Objects.requireNonNull(status, "status is required");
    Objects.requireNonNull(definitionJson, "definitionJson is required");
    Objects.requireNonNull(specSha256, "specSha256 is required");
  }

  /** Copies every consumed field out of the mutable entity; no entity or lazy reference escapes. */
  public static ResolvedDefinition of(QueryDefinition entity) {
    Objects.requireNonNull(entity, "definition is required");
    String spec = Objects.requireNonNull(entity.getDefinitionJson(), "definitionJson is required");
    return new ResolvedDefinition(
        Objects.requireNonNull(entity.getId(), "definition id is required"),
        Objects.requireNonNull(entity.getTenantId(), "definition tenantId is required"),
        entity.getVersion(),
        Objects.requireNonNull(entity.getQueryKey(), "queryKey is required"),
        QuerySourceKind.parse(entity.getSourceKind()),
        entity.getSourceRef(),
        Objects.requireNonNull(entity.getStatus(), "status is required"),
        entity.isExportAllowed(),
        entity.getAllowedGameIds(),
        entity.getAllowedEnvironmentIds(),
        entity.getAllowedZoneIds(),
        spec,
        sha256(spec));
  }

  public LegacyDefinitionScopeAllowlist scopeAllowlist() {
    return new LegacyDefinitionScopeAllowlist(allowedGameIds, allowedEnvironmentIds, allowedZoneIds);
  }

  static String sha256(String text) {
    try {
      byte[] digest =
          MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8));
      return HexFormat.of().formatHex(digest);
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException("SHA-256 is unavailable", e);
    }
  }
}
