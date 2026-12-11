package com.gmweb.service;

import com.gmweb.model.ExportJob;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.springframework.stereotype.Service;

/**
 * Builds the immutable artifact capture from explicit generation inputs.
 *
 * <p>The definition comes from the execution receipt, the rules from the plan that was actually
 * applied to every row, and the columns from the same ordered list used for encoding. The factory
 * never re-resolves the definition by {@code job.queryKey}, never reads a field policy, permission,
 * tenant context or request header, and never re-encodes the document.
 *
 * <p>All deterministic checks that do not need the completion clock run here, before
 * {@code objectStore.put}: the facts value is built once at a sentinel instant and the canonical
 * envelope is encoded to prove it fits the accepted codec budget. The real {@code generatedAt} is
 * supplied later by the completion transaction.
 */
@Service
public class LegacyExportArtifactFactory {
  public LegacyExportArtifactDraft capture(
      ExportJob job,
      ResolvedDefinition definition,
      ExportProjectionPlan plan,
      List<String> columns,
      Map<String, Object> generationRequest,
      Map<String, Object> executionHints,
      LegacyExportArtifactFacts.ArtifactScope scope,
      String objectKey,
      String watermark,
      byte[] content,
      int rowCount) {
    Objects.requireNonNull(job, "job is required");
    Objects.requireNonNull(definition, "definition is required");
    Objects.requireNonNull(content, "content is required");
    Objects.requireNonNull(job.getId(), "export job id is required");
    Objects.requireNonNull(job.getTenantId(), "export job tenant is required");
    Objects.requireNonNull(job.getFormat(), "export job format is required");

    LegacyExportArtifactFacts.Identity identity =
        new LegacyExportArtifactFacts.Identity(
            job.getTenantId(), job.getId(), job.getQueryKey(), job.getFormat(), objectKey, watermark);
    LegacyExportArtifactFacts.Definition capturedDefinition =
        new LegacyExportArtifactFacts.Definition(
            definition.id(),
            definition.tenantId(),
            definition.version(),
            definition.queryKey(),
            definition.sourceKind(),
            definition.sourceRef(),
            definition.specSha256());
    LegacyExportArtifactDraft draft =
        new LegacyExportArtifactDraft(
            identity,
            capturedDefinition,
            generationRequest,
            executionHints,
            scope,
            plan,
            columns,
            rowCount,
            ExportProjectionPlan.sha256(content),
            content.length,
            ExportDocument.contentType(job.getFormat()));
    // Fail before the object write when a legal-looking capture cannot fit the canonical envelope.
    LegacyExportArtifactFactsCodec.encode(draft.factsAt(Instant.EPOCH));
    return draft;
  }
}
