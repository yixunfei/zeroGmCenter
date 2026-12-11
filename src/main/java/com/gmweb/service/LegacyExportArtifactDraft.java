package com.gmweb.service;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Immutable, pre-validated capture of one artifact before the completion transaction.
 *
 * <p>The draft carries exactly what the completion owner needs to build the persisted facts: the job
 * identity, the definition value the bytes were produced from, the controlled generation request and
 * known execution hints, the captured scope relations, the plan that was actually applied, the final
 * ordered columns, and the digest/size/type of the one encoded {@code byte[]}.
 *
 * <p>It holds no entity, no mutable map/list/array, no row data and no payload text. The
 * {@code generatedAt} time is deliberately absent: only the completion transaction may read the
 * database clock.
 */
public record LegacyExportArtifactDraft(
    LegacyExportArtifactFacts.Identity identity,
    LegacyExportArtifactFacts.Definition definition,
    Map<String, Object> generationRequest,
    Map<String, Object> executionHints,
    LegacyExportArtifactFacts.ArtifactScope scope,
    ExportProjectionPlan plan,
    List<String> columns,
    int rowCount,
    String contentSha256,
    long contentLength,
    String contentType) {

  public LegacyExportArtifactDraft {
    Objects.requireNonNull(identity, "identity is required");
    Objects.requireNonNull(definition, "definition is required");
    Objects.requireNonNull(scope, "scope is required");
    Objects.requireNonNull(plan, "plan is required");
    Objects.requireNonNull(columns, "columns are required");
    generationRequest = LegacyExportJson.freezeObject(generationRequest, "generationRequest");
    executionHints = LegacyExportJson.freezeObject(executionHints, "executionHints");
    columns = List.copyOf(columns);
    if (rowCount < 0) throw fail("rowCount must not be negative");
    if (columns.size() != plan.rules().size())
      throw fail("columns must match the captured rules one to one");
    for (int index = 0; index < columns.size(); index++) {
      if (!columns.get(index).equals(plan.rules().get(index).field()))
        throw fail("columns must follow the captured rule order");
    }
    LegacyExportArtifactFacts.requireSha256(contentSha256, "contentSha256");
    if (contentLength < 0) throw fail("contentLength must not be negative");
    if (!ExportDocument.contentType(identity.format()).equals(contentType))
      throw fail("contentType does not match format");
  }

  /** Builds the schema-v1 value for one supplied completion time. */
  public LegacyExportArtifactFacts factsAt(Instant generatedAt) {
    return new LegacyExportArtifactFacts(
        LegacyExportArtifactFacts.SCHEMA_VERSION,
        identity,
        definition,
        new LegacyExportArtifactFacts.Generation(generationRequest, executionHints, generatedAt),
        scope,
        new LegacyExportArtifactFacts.Projection(
            columns, plan.planVersion(), plan.rules(), plan.planSha256()),
        new LegacyExportArtifactFacts.Content(contentSha256, contentLength, contentType));
  }

  private static LegacyExportArtifactFactsException fail(String reason) {
    return new LegacyExportArtifactFactsException(reason);
  }
}
