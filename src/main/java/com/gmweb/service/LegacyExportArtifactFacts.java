package com.gmweb.service;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Immutable schema-v1 facts for one legacy export artifact: what bytes were produced, from which
 * definition snapshot, under which captured column rules and scope.
 *
 * <p>This value is the in-memory contract only. It is not persisted, not captured by the worker and
 * not read by a download path yet; the generation chain will supply these inputs in a later slice.
 * Every nested value is validated and defensively copied, so a caller cannot change the facts by
 * mutating the maps, lists or entities it passed in.
 *
 * <p>{@code generatedAt} is a supplied completion time, never {@code Instant.now()}: the future
 * completion transaction passes the database clock. {@code toString()} is redacted because the
 * request and hint trees may contain private query parameters.
 */
public record LegacyExportArtifactFacts(
    int schemaVersion,
    Identity identity,
    Definition definition,
    Generation generation,
    ArtifactScope scope,
    Projection projection,
    Content content) {

  public static final int SCHEMA_VERSION = 1;

  /** Identity bounds come from the persisted columns the facts must stay comparable with. */
  static final int MAX_QUERY_KEY = 160;

  static final int MAX_OBJECT_KEY = 500;
  static final int MAX_WATERMARK = 160;
  static final int MAX_SOURCE_REF = 200;
  static final int MAX_FORMAT = 10;
  static final int MAX_CONTENT_TYPE = 20;

  /**
   * A column rule is roughly 150-250 canonical bytes; 500 columns keep the payload well inside the
   * codec cap while leaving ample room for the two input trees. No current export approaches it.
   */
  static final int MAX_COLUMNS = 500;

  /** {@code field_policies.field_name} is 120 characters, so a column name cannot be longer. */
  static final int MAX_COLUMN_NAME = 120;

  private static final Set<String> FORMATS = Set.of("CSV", "JSON");
  private static final Set<String> MASK_PATTERNS =
      Set.of("FULL", "ACCOUNT", "EMAIL", "PHONE", "GENERIC");
  private static final Pattern SHA256 = Pattern.compile("[0-9a-f]{64}");

  /**
   * A completion timestamp is a database clock reading of this run: before 1970 or after year 9999
   * it cannot be one, so the value is treated as corrupt rather than reformatted.
   */
  private static final Instant MIN_GENERATED_AT = Instant.EPOCH;

  private static final Instant MAX_GENERATED_AT = Instant.parse("9999-12-31T23:59:59Z");

  public LegacyExportArtifactFacts {
    if (schemaVersion != SCHEMA_VERSION) throw fail("schemaVersion must be 1");
    if (identity == null) throw fail("identity is required");
    if (definition == null) throw fail("definition is required");
    if (generation == null) throw fail("generation is required");
    if (scope == null) throw fail("scope is required");
    if (projection == null) throw fail("projection is required");
    if (content == null) throw fail("content is required");
    if (!identity.queryKey().equals(definition.queryKey()))
      throw fail("queryKey and resolvedDefinitionQueryKey must match");
    if (!contentTypeFor(identity.format()).equals(content.contentType()))
      throw fail("contentType does not match format");
  }

  /** Rebuilds the accepted plan value so later slices compare rules with one algorithm owner. */
  public ExportProjectionPlan plan() {
    return ExportProjectionPlan.of(projection.planVersion(), projection.rules());
  }

  static String contentTypeFor(String format) {
    return "JSON".equals(format) ? "application/json" : "text/csv";
  }

  @Override
  public String toString() {
    return "LegacyExportArtifactFacts[schemaVersion="
        + schemaVersion
        + ", tenantId="
        + identity.tenantId()
        + ", exportJobId="
        + identity.exportJobId()
        + "]";
  }

  /** Job identity copied from the locked export job. */
  public record Identity(
      long tenantId,
      long exportJobId,
      String queryKey,
      String format,
      String objectKey,
      String watermark) {

    public Identity {
      requirePositive(tenantId, "tenantId");
      requirePositive(exportJobId, "exportJobId");
      requireText(queryKey, "queryKey", MAX_QUERY_KEY);
      requireText(objectKey, "objectKey", MAX_OBJECT_KEY);
      requireText(watermark, "watermark", MAX_WATERMARK);
      if (format == null || format.length() > MAX_FORMAT || !FORMATS.contains(format))
        throw fail("format must be CSV or JSON");
    }
  }

  /**
   * The definition snapshot the bytes were produced from. {@code tenantId} may be the tenant-1
   * fallback, so it is deliberately not required to equal the job tenant. {@code sourceRef} is
   * non-null but may be empty: generation compares the captured ref against a non-null request
   * value, so a null ref can never reach a completed artifact.
   */
  public record Definition(
      long id,
      long tenantId,
      long version,
      String queryKey,
      QuerySourceKind sourceKind,
      String sourceRef,
      String specSha256) {

    public Definition {
      requirePositive(id, "resolvedDefinitionId");
      requirePositive(tenantId, "resolvedDefinitionTenantId");
      if (version < 0) throw fail("definitionVersion must not be negative");
      requireText(queryKey, "resolvedDefinitionQueryKey", MAX_QUERY_KEY);
      if (sourceKind == null) throw fail("sourceKind is required");
      if (sourceRef == null) throw fail("sourceRef is required");
      if (sourceRef.length() > MAX_SOURCE_REF) throw fail("sourceRef is too long");
      requireSha256(specSha256, "specSha256");
    }
  }

  /** Controlled generation inputs plus the supplied completion time. */
  public record Generation(
      Map<String, Object> request, Map<String, Object> hints, Instant generatedAt) {

    public Generation {
      request = LegacyExportJson.freezeObject(request, "generationRequest");
      hints = LegacyExportJson.freezeObject(hints, "executionHints");
      if (generatedAt == null) throw fail("generatedAt is required");
      if (generatedAt.isBefore(MIN_GENERATED_AT) || generatedAt.isAfter(MAX_GENERATED_AT))
        throw fail("generatedAt is outside the supported range");
    }
  }

  /**
   * Artifact scope plus the parent relations captured at generation time. A null id means
   * "unqualified" and is never rewritten into a wildcard; a child id without its parent relation is
   * rejected instead of being stored ownerless.
   */
  public record ArtifactScope(
      LegacyArtifactScope scope, Long environmentGameId, Long zoneEnvironmentId, Long zoneGameId) {

    public ArtifactScope {
      if (scope == null) throw fail("artifactScope is required");
      Long gameId = scope.gameId();
      Long environmentId = scope.environmentId();
      Long zoneId = scope.zoneId();
      requireOptionalPositive(gameId, "artifactScope.gameId");
      requireOptionalPositive(environmentId, "artifactScope.environmentId");
      requireOptionalPositive(zoneId, "artifactScope.zoneId");
      requireOptionalPositive(environmentGameId, "environmentGameId");
      requireOptionalPositive(zoneEnvironmentId, "zoneEnvironmentId");
      requireOptionalPositive(zoneGameId, "zoneGameId");
      if (environmentId == null && environmentGameId != null)
        throw fail("environmentGameId requires environmentId");
      if (environmentId != null && environmentGameId == null)
        throw fail("environmentId requires environmentGameId");
      if (zoneId == null && (zoneEnvironmentId != null || zoneGameId != null))
        throw fail("zone relations require zoneId");
      if (zoneId != null && (zoneEnvironmentId == null || zoneGameId == null))
        throw fail("zoneId requires zoneEnvironmentId and zoneGameId");
      if (environmentId != null
          && zoneEnvironmentId != null
          && !environmentId.equals(zoneEnvironmentId))
        throw fail("zoneEnvironmentId conflicts with environmentId");
      if (gameId != null && environmentGameId != null && !gameId.equals(environmentGameId))
        throw fail("environmentGameId conflicts with gameId");
      if (gameId != null && zoneGameId != null && !gameId.equals(zoneGameId))
        throw fail("zoneGameId conflicts with gameId");
      if (environmentGameId != null
          && zoneGameId != null
          && !environmentGameId.equals(zoneGameId))
        throw fail("zoneGameId conflicts with environmentGameId");
    }
  }

  /** Ordered columns of the encoded artifact with exactly one captured rule per column. */
  public record Projection(
      List<String> columns, int planVersion, List<ExportColumnRule> rules, String planSha256) {

    public Projection {
      if (planVersion != ExportProjectionPlan.CURRENT_VERSION)
        throw fail("planVersion must be the current version");
      List<String> columnCopy =
          new ArrayList<>(Objects.requireNonNull(columns, "columns are required"));
      List<ExportColumnRule> ruleCopy =
          new ArrayList<>(Objects.requireNonNull(rules, "rules are required"));
      if (columnCopy.isEmpty()) throw fail("columns must not be empty");
      if (columnCopy.size() > MAX_COLUMNS) throw fail("columns exceed the column limit");
      if (columnCopy.size() != ruleCopy.size())
        throw fail("rules must match columns one to one");
      Set<String> seen = new HashSet<>();
      for (int index = 0; index < columnCopy.size(); index++) {
        String column = columnCopy.get(index);
        if (column == null || column.isBlank()) throw fail("columns must not be blank");
        if (column.length() > MAX_COLUMN_NAME) throw fail("a column name is too long");
        if (!seen.add(column)) throw fail("columns must not repeat");
        ExportColumnRule rule = ruleCopy.get(index);
        if (rule == null) throw fail("rules must not contain null");
        if (!column.equals(rule.field())) throw fail("rules must follow the column order");
        if (ExportColumnRule.MASKED.equals(rule.effect())
            && !MASK_PATTERNS.contains(rule.pattern()))
          throw fail("a masked rule must use a canonical mask pattern");
      }
      requireSha256(planSha256, "planSha256");
      if (!ExportProjectionPlan.of(planVersion, ruleCopy).planSha256().equals(planSha256))
        throw fail("planSha256 does not match the rules");
      columns = Collections.unmodifiableList(columnCopy);
      rules = Collections.unmodifiableList(ruleCopy);
    }
  }

  /** Digest and size of the encoded document; the bytes themselves are never stored in facts. */
  public record Content(String sha256, long length, String contentType) {

    public Content {
      requireSha256(sha256, "contentSha256");
      if (length < 0 || length > Integer.MAX_VALUE) throw fail("contentLength is out of range");
      if (contentType == null || contentType.length() > MAX_CONTENT_TYPE)
        throw fail("contentType is required");
    }
  }

  private static void requirePositive(long value, String field) {
    if (value <= 0) throw fail(field + " must be positive");
  }

  private static void requireOptionalPositive(Long value, String field) {
    if (value != null && value <= 0) throw fail(field + " must be positive");
  }

  private static void requireText(String value, String field, int maxLength) {
    if (value == null || value.isBlank()) throw fail(field + " is required");
    if (value.length() > maxLength) throw fail(field + " is too long");
  }

  static void requireSha256(String value, String field) {
    if (value == null || !SHA256.matcher(value).matches())
      throw fail(field + " must be 64 lowercase hex characters");
  }

  private static LegacyExportArtifactFactsException fail(String reason) {
    return new LegacyExportArtifactFactsException(reason);
  }
}
