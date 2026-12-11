package com.gmweb.service;

import com.gmweb.model.QueryDefinition;
import java.util.Objects;

/**
 * Minimal value interface for the external query branch.
 *
 * <p>{@link DataSourceQueryService} executes and selects fields from this value only; the entity
 * overloads exist for the interactive entry points and delegate here. The definition is never
 * re-read from the repository between resolution and execution.
 */
public record ExternalQueryInput(
    QuerySourceKind sourceKind, String sourceRef, String definitionJson) {

  public ExternalQueryInput {
    Objects.requireNonNull(sourceKind, "sourceKind is required");
    Objects.requireNonNull(definitionJson, "definitionJson is required");
  }

  public static ExternalQueryInput of(QueryDefinition entity) {
    Objects.requireNonNull(entity, "definition is required");
    return new ExternalQueryInput(
        QuerySourceKind.parse(entity.getSourceKind()),
        entity.getSourceRef(),
        Objects.requireNonNull(entity.getDefinitionJson(), "definitionJson is required"));
  }

  public static ExternalQueryInput of(ResolvedDefinition value) {
    Objects.requireNonNull(value, "definition is required");
    return new ExternalQueryInput(value.sourceKind(), value.sourceRef(), value.definitionJson());
  }
}
