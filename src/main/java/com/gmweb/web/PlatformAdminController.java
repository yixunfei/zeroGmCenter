package com.gmweb.web;

import com.gmweb.model.*;
import com.gmweb.security.AuthorizationService;
import com.gmweb.service.TenantAdminService;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.bind.annotation.*;

import java.security.Principal;
import java.util.*;

/** Tenant, game, environment, team and quota administration (roadmap 4.1). */
@RestController
@RequestMapping("/api/admin/platform")
public class PlatformAdminController {
  private final TenantAdminService service;
  private final AuthorizationService authorization;

  public PlatformAdminController(TenantAdminService service, AuthorizationService authorization) {
    this.service = service;
    this.authorization = authorization;
  }

  private void require(String permission) {
    authorization.require(SecurityContextHolder.getContext().getAuthentication(), permission);
  }

  private String actor(Principal principal) {
    return principal == null ? "system" : principal.getName();
  }

  // ---------------------------------------------------------------------- tenant

  @GetMapping("/tenant")
  public ApiResponse<Tenant> tenant() {
    require("config:read");
    return ApiResponse.ok(service.current());
  }

  @PutMapping("/tenant")
  public ApiResponse<Tenant> updateTenant(@RequestBody Map<String, Object> body, Principal principal) {
    require("config:write");
    return ApiResponse.ok(service.updateProfile(body, actor(principal)));
  }

  @PostMapping("/tenant/state")
  public ApiResponse<Tenant> transition(@RequestBody Map<String, Object> body, Principal principal) {
    require("config:release");
    return ApiResponse.ok(service.transition(String.valueOf(body.get("state")),
        body.get("reason") == null ? null : String.valueOf(body.get("reason")), actor(principal)));
  }

  @GetMapping("/tenant/lifecycle-events")
  public ApiResponse<List<TenantLifecycleEvent>> lifecycleEvents() {
    require("audit:read");
    return ApiResponse.ok(service.lifecycleHistory());
  }

  // ---------------------------------------------------------------------- quotas

  @GetMapping("/quotas")
  public ApiResponse<List<TenantQuota>> quotas() {
    require("config:read");
    return ApiResponse.ok(service.quotas());
  }

  @PutMapping("/quotas/{key}")
  public ApiResponse<TenantQuota> setQuota(@PathVariable String key, @RequestBody Map<String, Object> body,
      Principal principal) {
    require("config:release");
    long limit = Long.parseLong(String.valueOf(body.getOrDefault("limit", 0)));
    boolean enforced = !Boolean.FALSE.equals(body.get("enforced"));
    return ApiResponse.ok(service.setQuota(key, limit, enforced, actor(principal)));
  }

  // ----------------------------------------------------------------------- games

  @GetMapping("/games")
  public ApiResponse<List<Game>> games() {
    require("config:read");
    return ApiResponse.ok(service.games());
  }

  @GetMapping("/games/{id}")
  public ApiResponse<Game> game(@PathVariable long id) {
    require("config:read");
    return ApiResponse.ok(service.game(id));
  }

  @PostMapping("/games")
  public ApiResponse<Game> createGame(@RequestBody Map<String, Object> body, Principal principal) {
    require("config:write");
    return ApiResponse.ok(service.createGame(body, actor(principal)));
  }

  @PutMapping("/games/{id}")
  public ApiResponse<Game> updateGame(@PathVariable long id, @RequestBody Map<String, Object> body,
      Principal principal) {
    require("config:write");
    return ApiResponse.ok(service.updateGame(id, body, actor(principal)));
  }

  // ---------------------------------------------------------------- environments

  @GetMapping("/environments")
  public ApiResponse<List<GameEnvironment>> environments(@RequestParam(required = false) Long gameId) {
    require("config:read");
    return ApiResponse.ok(service.environments(gameId));
  }

  @GetMapping("/environments/{id}")
  public ApiResponse<GameEnvironment> environment(@PathVariable long id) {
    require("config:read");
    return ApiResponse.ok(service.environment(id));
  }

  @PostMapping("/games/{gameId}/environments")
  public ApiResponse<GameEnvironment> createEnvironment(@PathVariable long gameId,
      @RequestBody Map<String, Object> body, Principal principal) {
    require("config:write");
    if (TenantAdminService.changesPlayerCapability(body)) requirePlayerBindingPermission(gameId, null);
    return ApiResponse.ok(service.createEnvironment(gameId, body, actor(principal)));
  }

  @PutMapping("/environments/{id}")
  public ApiResponse<GameEnvironment> updateEnvironment(@PathVariable long id, @RequestBody Map<String, Object> body,
      Principal principal) {
    require("config:write");
    if (TenantAdminService.changesPlayerCapability(body)) requirePlayerBindingPermission(service.environment(id).getGameId(), id);
    return ApiResponse.ok(service.updateEnvironment(id, body, actor(principal)));
  }

  private void requirePlayerBindingPermission(long game, Long environment) {
    if (!authorization.hasResourcePermission(
        SecurityContextHolder.getContext().getAuthentication(), "config:write", game, environment, null))
      throw new org.springframework.security.access.AccessDeniedException("Missing game environment configuration permission");
  }

  // ----------------------------------------------------------------------- teams

  @GetMapping("/teams")
  public ApiResponse<List<Team>> teams() {
    require("users:read");
    return ApiResponse.ok(service.teams());
  }

  @PostMapping("/teams")
  public ApiResponse<Team> createTeam(@RequestBody Map<String, Object> body, Principal principal) {
    require("users:manage");
    return ApiResponse.ok(service.createTeam(body, actor(principal)));
  }

  @GetMapping("/teams/{id}/members")
  public ApiResponse<List<TeamMember>> teamMembers(@PathVariable long id) {
    require("users:read");
    return ApiResponse.ok(service.teamMembers(id));
  }

  @PostMapping("/teams/{id}/members")
  public ApiResponse<TeamMember> addTeamMember(@PathVariable long id, @RequestBody Map<String, Object> body,
      Principal principal) {
    require("users:manage");
    long userId = Long.parseLong(String.valueOf(body.get("userId")));
    return ApiResponse.ok(service.addTeamMember(id, userId, Objects.toString(body.get("teamRole"), "MEMBER"),
        actor(principal)));
  }

  @DeleteMapping("/teams/{id}/members/{userId}")
  public ApiResponse<Void> removeTeamMember(@PathVariable long id, @PathVariable long userId, Principal principal) {
    require("users:manage");
    service.removeTeamMember(id, userId, actor(principal));
    return ApiResponse.ok(null);
  }
}
