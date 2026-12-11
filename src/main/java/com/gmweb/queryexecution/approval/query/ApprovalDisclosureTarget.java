package com.gmweb.queryexecution.approval.query;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.ObjectReader;
import com.gmweb.model.GameEnvironment;
import com.gmweb.model.Zone;
import com.gmweb.queryexecution.DatasetJob;
import com.gmweb.queryexecution.ExecutionContract.Spec;
import com.gmweb.repo.GameEnvironmentRepository;
import com.gmweb.repo.ZoneRepository;
import com.gmweb.routing.DatasetRepository;
import com.gmweb.security.ApprovalValueScope;
import java.util.Objects;
import org.springframework.stereotype.Component;

/** Validates the stored identities used to disclose values through a narrow grant. */
@Component
final class ApprovalDisclosureTarget {
  private final DatasetRepository datasets;
  private final GameEnvironmentRepository environments;
  private final ZoneRepository zones;
  private final ObjectReader frozenJson;

  ApprovalDisclosureTarget(DatasetRepository datasets, GameEnvironmentRepository environments,
      ZoneRepository zones, ObjectMapper json) {
    this.datasets = datasets;
    this.environments = environments;
    this.zones = zones;
    this.frozenJson = json.readerFor(JsonNode.class).with(
        DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY, DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
  }

  static ApprovalValueScope.Target ids(DatasetJob job, Spec spec) {
    var context = spec.definition().context();
    return context == null ? new ApprovalValueScope.Target(null, null, null)
        : new ApprovalValueScope.Target(job.getGameId(), context.environmentId(), context.zoneId());
  }

  boolean proven(DatasetJob job, Spec spec) {
    var target = ids(job, spec);
    if (target.gameId() == null || !exactStoredIds(job, spec, target)) return false;
    long tenant = job.getTenantId();
    if (datasets.findByTenantIdAndId(tenant, spec.datasetId())
        .filter(dataset -> dataset.getGameId() == target.gameId()).isEmpty()) return false;
    Long environmentId = target.environmentId();
    if (target.zoneId() != null) {
      Zone zone = zones.findByTenantIdAndId(tenant, target.zoneId()).filter(Zone::isEnabled).orElse(null);
      if (zone == null || !Objects.equals(zone.getGameId(), target.gameId())
          || (environmentId != null && !environmentId.equals(zone.getEnvironmentId()))) return false;
      // A zone-only snapshot does not grant ENVIRONMENT coverage. Its current parent still
      // has to belong to the same game when the zone carries a parent reference.
      environmentId = zone.getEnvironmentId();
    }
    return environmentId == null || environments.findByTenantIdAndId(tenant, environmentId)
        .filter(GameEnvironment::isEnabled)
        .filter(environment -> Objects.equals(environment.getGameId(), target.gameId())).isPresent();
  }

  private boolean exactStoredIds(DatasetJob job, Spec spec, ApprovalValueScope.Target target) {
    JsonNode root;
    try {
      root = frozenJson.readValue(job.getSpecJson());
    } catch (JsonProcessingException malformed) {
      return false;
    }
    String definition = spec.stamp() != null && spec.stamp().versionedQueryDefinition()
        ? Spec.VERSIONED_DEFINITION_JSON : "definition";
    JsonNode context = root.path(definition).path("context");
    return spec.datasetId() == spec.stamp().datasetId() && context.isObject()
        && exactId(root.path("datasetId"), spec.datasetId())
        && exactId(root.path("stamp").path("datasetId"), spec.datasetId())
        && exactId(context.path("environmentId"), target.environmentId())
        && exactId(context.path("zoneId"), target.zoneId());
  }

  private static boolean exactId(JsonNode node, Long id) {
    return id == null ? node.isMissingNode() || node.isNull()
        : id > 0 && node.isIntegralNumber() && node.canConvertToLong() && node.longValue() == id;
  }
}
