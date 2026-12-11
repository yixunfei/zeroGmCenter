package com.gmweb.web;

import com.gmweb.model.DataSourceRoute;
import com.gmweb.security.AuthorizationService;
import com.gmweb.security.TenantContext;
import com.gmweb.service.DataSourceConnectorRegistry;
import com.gmweb.service.DataSourceRouteService;
import com.gmweb.service.ServerSourceRoutes;
import java.security.Principal;
import java.util.List;
import java.util.Map;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/data-sources")
public class DataSourceRouteController {
  private final DataSourceRouteService routes;
  private final DataSourceConnectorRegistry connectors;
  private final AuthorizationService authorization;

  public DataSourceRouteController(DataSourceRouteService routes, DataSourceConnectorRegistry connectors,
      AuthorizationService authorization) {
    this.routes = routes;
    this.connectors = connectors;
    this.authorization = authorization;
  }

  private void require(String permission) {
    authorization.require(SecurityContextHolder.getContext().getAuthentication(), permission);
  }

  private String actor(Principal principal) { return principal == null ? "system" : principal.getName(); }

  @GetMapping("/connectors")
  public ApiResponse<List<Map<String, Object>>> connectors() {
    require("config:read");
    return ApiResponse.ok(connectors.list());
  }

  @GetMapping("/routes")
  public ApiResponse<List<DataSourceRoute>> list(@RequestParam(required = false) Long gameId,
      @RequestParam(required = false) Long environmentId, @RequestParam(required = false) Long zoneId,
      @RequestParam(required = false) String purpose) {
    require("config:read");
    return ApiResponse.ok(routes.list(gameId, environmentId, zoneId, purpose));
  }

  @PostMapping("/routes")
  public ApiResponse<DataSourceRoute> create(@RequestBody Map<String, Object> body, Principal principal) {
    require("config:write");
    return ApiResponse.ok(routes.save(null, body, actor(principal)));
  }

  @PutMapping("/routes/{id}")
  public ApiResponse<DataSourceRoute> update(@PathVariable long id, @RequestBody Map<String, Object> body,
      Principal principal) {
    require("config:write");
    return ApiResponse.ok(routes.save(id, body, actor(principal)));
  }

  @PostMapping("/routes/{id}/enable")
  public ApiResponse<DataSourceRoute> enable(@PathVariable long id,
      @RequestParam(defaultValue = "true") boolean enabled, Principal principal) {
    require("config:write");
    return ApiResponse.ok(routes.toggle(id, enabled, actor(principal)));
  }

  @DeleteMapping("/routes/{id}")
  public ApiResponse<Void> delete(@PathVariable long id, Principal principal) {
    require("config:write");
    routes.delete(id, actor(principal));
    return ApiResponse.ok(null);
  }

  @PostMapping("/routes/{id}/test")
  public ApiResponse<Map<String, Object>> test(@PathVariable long id, Principal principal) {
    require("datasource:execute");
    return ApiResponse.ok(routes.test(id, actor(principal)));
  }

  @GetMapping("/routes/{id}/health")
  public ApiResponse<Map<String, Object>> health(@PathVariable long id) {
    require("config:read");
    return ApiResponse.ok(routes.health(id));
  }

  @PostMapping("/resolve")
  public ApiResponse<Map<String, Object>> resolve(@RequestParam(defaultValue = "DEFAULT") String purpose) {
    require("datasource:execute");
    if (ServerSourceRoutes.PURPOSE.equalsIgnoreCase(purpose)
        && !authorization.hasResourcePermission(SecurityContextHolder.getContext().getAuthentication(), "datasource:execute",
            TenantContext.gameId(), TenantContext.environmentId(), TenantContext.zoneId()))
      throw new org.springframework.security.access.AccessDeniedException("缺少当前区服的数据源读取权限");
    DataSourceRoute route = routes.resolve(purpose)
        .orElseThrow(() -> new IllegalArgumentException("No data source route is available for the current scope"));
    Map<String, Object> result = new java.util.LinkedHashMap<>();
    result.put("routeId", route.getId());
    result.put("dataSourceId", route.getDataSourceId());
    result.put("purpose", route.getPurpose());
    result.put("role", route.getRole());
    result.put("healthStatus", route.getHealthStatus());
    return ApiResponse.ok(result);
  }
}
