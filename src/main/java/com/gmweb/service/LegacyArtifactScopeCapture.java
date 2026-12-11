package com.gmweb.service;

import com.gmweb.model.GameEnvironment;
import com.gmweb.model.Zone;
import com.gmweb.repo.GameEnvironmentRepository;
import com.gmweb.repo.ZoneRepository;
import java.util.Objects;
import org.springframework.stereotype.Service;

/**
 * Captures the immutable parent relations of one artifact scope.
 *
 * <p>Every lookup is tenant-qualified and uses the explicit generation tenant, never a request
 * header or the logged-in subject. A child id without a resolvable parent, a cross-tenant id, or two
 * parent rows that disagree about the game fail closed before the artifact is written; a null id
 * stays null and is never rewritten into a wildcard.
 *
 * <p>This owner only reads existing game/environment/zone relations. It does not implement subject
 * membership checks (LR-05) and does not claim the external query itself was scope-filtered.
 */
@Service
public class LegacyArtifactScopeCapture {
  private final GameEnvironmentRepository environments;
  private final ZoneRepository zones;

  public LegacyArtifactScopeCapture(
      GameEnvironmentRepository environments, ZoneRepository zones) {
    this.environments = environments;
    this.zones = zones;
  }

  public LegacyExportArtifactFacts.ArtifactScope capture(
      long tenantId, LegacyArtifactScope scope) {
    Objects.requireNonNull(scope, "artifact scope is required");
    Long gameId = scope.gameId();
    Long environmentId = scope.environmentId();
    Long zoneId = scope.zoneId();

    Long environmentGameId = null;
    if (environmentId != null) {
      GameEnvironment environment =
          environments
              .findByTenantIdAndId(tenantId, environmentId)
              .orElseThrow(() -> fail("artifact scope environment is not available"));
      environmentGameId = environment.getGameId();
      if (environmentGameId == null) throw fail("artifact scope environment has no game");
      if (gameId != null && !gameId.equals(environmentGameId))
        throw fail("artifact scope game conflicts with its environment");
    }

    Long zoneEnvironmentId = null;
    Long zoneGameId = null;
    if (zoneId != null) {
      Zone zone =
          zones
              .findByTenantIdAndId(tenantId, zoneId)
              .orElseThrow(() -> fail("artifact scope zone is not available"));
      zoneEnvironmentId = zone.getEnvironmentId();
      zoneGameId = zone.getGameId();
      if (zoneEnvironmentId == null || zoneGameId == null)
        throw fail("artifact scope zone has no parent relation");
      if (environmentId != null && !environmentId.equals(zoneEnvironmentId))
        throw fail("artifact scope environment conflicts with its zone");
      if (gameId != null && !gameId.equals(zoneGameId))
        throw fail("artifact scope game conflicts with its zone");
      GameEnvironment parent =
          environments
              .findByTenantIdAndId(tenantId, zoneEnvironmentId)
              .orElseThrow(() -> fail("artifact scope zone environment is not available"));
      if (parent.getGameId() == null || !parent.getGameId().equals(zoneGameId))
        throw fail("artifact scope zone parents disagree about the game");
    }

    return new LegacyExportArtifactFacts.ArtifactScope(
        scope, environmentGameId, zoneEnvironmentId, zoneGameId);
  }

  private static LegacyExportArtifactFactsException fail(String reason) {
    return new LegacyExportArtifactFactsException(reason);
  }
}
