package com.gmweb.web;

import com.gmweb.model.*;
import com.gmweb.security.AuthorizationService;
import com.gmweb.service.ResourceRegistryService;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.bind.annotation.*;

import java.security.Principal;
import java.util.*;

/** Resource registry and configuration release API (roadmap 4.2, META-001/META-002). */
@RestController
@RequestMapping("/api/resources")
public class ResourceRegistryController {
  private final ResourceRegistryService resources;
  private final AuthorizationService authorization;

  public ResourceRegistryController(ResourceRegistryService resources, AuthorizationService authorization) {
    this.resources = resources;
    this.authorization = authorization;
  }

  private void require(String permission) {
    authorization.require(SecurityContextHolder.getContext().getAuthentication(), permission);
  }

  private String actor(Principal principal) {
    return principal == null ? "system" : principal.getName();
  }

  @GetMapping
  public ApiResponse<List<ResourceDefinition>> list() {
    require("config:read");
    return ApiResponse.ok(resources.list());
  }

  @GetMapping("/{id}")
  public ApiResponse<ResourceDefinition> get(@PathVariable long id) {
    require("config:read");
    return ApiResponse.ok(resources.get(id));
  }

  @PostMapping
  public ApiResponse<ResourceDefinition> create(@RequestBody Map<String, Object> body, Principal principal) {
    require("config:write");
    return ApiResponse.ok(resources.create(body, actor(principal)));
  }

  @PutMapping("/{id}")
  public ApiResponse<ResourceDefinition> update(@PathVariable long id, @RequestBody Map<String, Object> body,
      Principal principal) {
    require("config:write");
    return ApiResponse.ok(resources.update(id, body, actor(principal)));
  }

  @GetMapping("/{id}/versions")
  public ApiResponse<List<ResourceVersion>> versions(@PathVariable long id) {
    require("config:read");
    return ApiResponse.ok(resources.versionHistory(id));
  }

  @GetMapping("/{id}/validate")
  public ApiResponse<Map<String, Object>> validate(@PathVariable long id) {
    require("config:read");
    return ApiResponse.ok(resources.validate(id));
  }

  @GetMapping("/{id}/diff")
  public ApiResponse<Map<String, Object>> diff(@PathVariable long id, @RequestParam int from, @RequestParam int to) {
    require("config:read");
    return ApiResponse.ok(resources.diff(id, from, to));
  }

  @GetMapping("/{id}/references")
  public ApiResponse<Map<String, Object>> references(@PathVariable long id) {
    require("config:read");
    return ApiResponse.ok(resources.references(id));
  }

  @PostMapping("/{id}/publish")
  @ResponseStatus(org.springframework.http.HttpStatus.ACCEPTED)
  public ApiResponse<ResourceVersion> publish(@PathVariable long id, @RequestBody(required = false) Map<String, Object> body,
      Principal principal) {
    require("config:release");
    String note = body == null ? null : Objects.toString(body.get("changeNote"), null);
    return ApiResponse.ok(resources.publish(id, note, actor(principal)));
  }

  @PostMapping("/{id}/rollback")
  public ApiResponse<ResourceDefinition> rollback(@PathVariable long id, @RequestParam int version, Principal principal) {
    require("config:release");
    return ApiResponse.ok(resources.rollback(id, version, actor(principal)));
  }

  @PostMapping("/{id}/retire")
  public ApiResponse<ResourceDefinition> retire(@PathVariable long id, Principal principal) {
    require("config:release");
    return ApiResponse.ok(resources.retire(id, actor(principal)));
  }

  @GetMapping("/packages/export")
  public ApiResponse<Map<String, Object>> exportPackage(@RequestParam(required = false) List<Long> ids) {
    require("config:read");
    return ApiResponse.ok(resources.exportPackage(ids));
  }

  @PostMapping("/packages/import")
  public ApiResponse<Map<String, Object>> importPackage(@RequestBody Map<String, Object> body,
      @RequestParam(defaultValue = "true") boolean dryRun, Principal principal) {
    require("config:write");
    return ApiResponse.ok(resources.importPackage(body, dryRun, actor(principal)));
  }

  @GetMapping("/releases")
  public ApiResponse<List<ConfigRelease>> releases() {
    require("config:read");
    return ApiResponse.ok(resources.releases());
  }

  @PostMapping("/releases")
  public ApiResponse<ConfigRelease> registerRelease(@RequestBody Map<String, Object> body, Principal principal) {
    require("config:write");
    String key = Objects.toString(body.get("releaseKey"), null);
    @SuppressWarnings("unchecked")
    Map<String, Object> manifest = body.get("manifest") instanceof Map<?, ?> raw
        ? (Map<String, Object>) raw : Map.of();
    return ApiResponse.ok(resources.registerRelease(key, manifest, Objects.toString(body.get("signature"), null),
        actor(principal)));
  }
}
