package com.gmweb.service;

import com.gmweb.model.Game;
import com.gmweb.model.GameEnvironment;
import com.gmweb.model.Tenant;
import com.gmweb.model.Zone;
import com.gmweb.repo.GameEnvironmentRepository;
import com.gmweb.repo.GameRepository;
import com.gmweb.repo.TenantRepository;
import com.gmweb.repo.ZoneRepository;
import com.gmweb.security.TenantContext;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Resolves and validates the request scope (tenant, game, environment, zone).
 *
 * <p>Headers never select a tenant; they only narrow the game/environment/zone inside the
 * tenant that the verified JWT already pinned. An unresolvable header fails closed so a
 * typo cannot silently widen a query to every game.
 */
@Service
public class ScopeContextService {
  private final GameRepository games;
  private final GameEnvironmentRepository environments;
  private final TenantRepository tenants;
  private final ZoneRepository zones;

  public ScopeContextService(GameRepository games, GameEnvironmentRepository environments, TenantRepository tenants,
      ZoneRepository zones) {
    this.games = games;
    this.environments = environments;
    this.tenants = tenants;
    this.zones = zones;
  }

  public Tenant loadTenant(long tenantId) {
    return tenants.findById(tenantId).orElseThrow(() -> new IllegalArgumentException("Tenant does not exist"));
  }

  /** Typed absence for the legacy approval read route; repository failures propagate unchanged. */
  public java.util.Optional<Tenant> findTenantForLegacyApprovalRead(long tenantId) {
    return tenants.findById(tenantId);
  }

  /** Accepts either the numeric id or the tenant-unique game key. */
  public Game resolveGame(long tenantId, String reference) {
    if (reference == null || reference.isBlank()) return null;
    String value = reference.trim();
    if (value.matches("\\d+")) {
      return games.findByTenantIdAndId(tenantId, Long.parseLong(value))
          .orElseThrow(() -> new IllegalArgumentException("Game is not available in this tenant"));
    }
    return games.findByTenantIdAndGameKey(tenantId, value)
        .orElseThrow(() -> new IllegalArgumentException("Game is not available in this tenant"));
  }

  /** Accepts the numeric id, or a key that is unique within the resolved game. */
  public GameEnvironment resolveEnvironment(long tenantId, Long gameId, String reference) {
    if (reference == null || reference.isBlank()) return null;
    String value = reference.trim();
    if (value.matches("\\d+")) {
      GameEnvironment environment = environments.findByTenantIdAndId(tenantId, Long.parseLong(value))
          .orElseThrow(() -> new IllegalArgumentException("Environment is not available in this tenant"));
      if (gameId != null && !gameId.equals(environment.getGameId())) {
        throw new IllegalArgumentException("Environment does not belong to the selected game");
      }
      return environment;
    }
    if (gameId == null) throw new IllegalArgumentException("A game is required to resolve an environment key");
    return environments.findByTenantIdAndGameIdAndEnvironmentKey(tenantId, gameId, value)
        .orElseThrow(() -> new IllegalArgumentException("Environment is not available in this game"));
  }

  public Game requireGame(long gameId) {
    long tenant = TenantContext.require();
    return games.findByTenantIdAndId(tenant, gameId)
        .orElseThrow(() -> new IllegalArgumentException("Game is not available in this tenant"));
  }

  /**
   * Resolves a zone scoped to the tenant. The zone model has no game/environment column yet, so the
   * tenant is the enforced boundary and the caller must not treat a zone header as widening scope.
   */
  public Zone resolveZone(long tenantId, String reference) {
    if (reference == null || reference.isBlank()) return null;
    String value = reference.trim();
    if (value.matches("\\d+")) {
      return zones.findByTenantIdAndId(tenantId, Long.parseLong(value))
          .orElseThrow(() -> new IllegalArgumentException("Zone is not available in this tenant"));
    }
    return zones.findAll().stream()
        .filter(zone -> tenantId == (zone.getTenantId() == null ? 1L : zone.getTenantId()))
        .filter(zone -> value.equals(zone.getName()))
        .findFirst()
        .orElseThrow(() -> new IllegalArgumentException("Zone is not available in this tenant"));
  }

  public GameEnvironment requireEnvironment(long environmentId) {
    long tenant = TenantContext.require();
    return environments.findByTenantIdAndId(tenant, environmentId)
        .orElseThrow(() -> new IllegalArgumentException("Environment is not available in this tenant"));
  }

  public GameEnvironment findEnvironment(long environmentId) {
    return environments.findByTenantIdAndId(TenantContext.require(), environmentId).orElse(null);
  }

  @Transactional(readOnly = true)
  public void requireEnvironmentAccess(long tenantId, Long gameId, Long environmentId) {
    GameEnvironment environment = environments.findByTenantIdAndId(tenantId, environmentId)
        .orElseThrow(() -> new IllegalArgumentException("Environment is not available in this tenant"));
    if (gameId != null && !gameId.equals(environment.getGameId())) {
      throw new IllegalArgumentException("Environment does not belong to the selected game");
    }
  }
}
