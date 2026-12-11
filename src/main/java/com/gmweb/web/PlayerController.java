package com.gmweb.web;

import com.gmweb.model.Player;
import com.gmweb.security.AuthorizationService;
import com.gmweb.service.PlayerDirectory;
import java.security.Principal;
import java.util.Map;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/players")
public class PlayerController {
  private final PlayerDirectory directory;
  private final AuthorizationService authorization;

  public PlayerController(PlayerDirectory directory, AuthorizationService authorization) {
    this.directory = directory;
    this.authorization = authorization;
  }

  @GetMapping public ApiResponse<PlayerDirectory.Listing> all(@RequestParam(defaultValue = "0") int page,
      @RequestParam(defaultValue = "20") int size, @RequestParam(defaultValue = "") String search) {
    require("players:read");
    return ApiResponse.ok(directory.search(search, page, size));
  }

  @GetMapping("/{id}") public ApiResponse<Map<String, Object>> get(@PathVariable long id) {
    require("players:read");
    return ApiResponse.ok(directory.get(id));
  }

  @GetMapping("/{id}/activity") public ApiResponse<PlayerDirectory.History> activity(
      @PathVariable long id, @RequestParam(defaultValue = "0") int page) {
    require("players:read");
    require("analytics:read");
    return ApiResponse.ok(directory.activity(id, page));
  }

  @GetMapping("/{id}/orders") public ApiResponse<PlayerDirectory.History> orders(
      @PathVariable long id, @RequestParam(defaultValue = "0") int page) {
    require("players:read");
    require("payments:read");
    return ApiResponse.ok(directory.orders(id, page));
  }

  @PatchMapping("/{id}") public ApiResponse<Map<String, Object>> update(@PathVariable long id, @RequestBody Player input, Principal actor) {
    require("players:write");
    return ApiResponse.ok(directory.update(id, input, actor == null ? "system" : actor.getName()));
  }

  private void require(String permission) {
    if (!authorization.hasTenantPermission(SecurityContextHolder.getContext().getAuthentication(), permission))
      throw new AccessDeniedException("Missing tenant permission: " + permission);
  }
}
