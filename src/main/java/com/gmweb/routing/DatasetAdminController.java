package com.gmweb.routing;

import com.gmweb.routing.RoutingContract.*;
import com.gmweb.web.ApiResponse;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import java.security.Principal;
import java.util.List;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

@RestController @RequestMapping("/api/data-platform")
@PreAuthorize("hasRole('ADMIN') and @authorizationService.has(authentication, 'config:write')")
public class DatasetAdminController {
  private final DatasetCatalogService catalog;
  private final DatasetRoutingService routes;
  private final DatasetAuthorization authorization;
  private final RoutingContextService contexts;
  private final DatasetLifecycleService lifecycle;
  public DatasetAdminController(DatasetCatalogService catalog, DatasetRoutingService routes, DatasetAuthorization authorization, RoutingContextService contexts, DatasetLifecycleService lifecycle) {
    this.catalog = catalog; this.routes = routes; this.authorization = authorization; this.contexts = contexts;
    this.lifecycle = lifecycle;
  }
  @DeleteMapping("/datasets/{id}") public ApiResponse<Void> deleteDataset(@PathVariable long id, @RequestParam long version, Principal actor) {
    lifecycle.deleteDataset(id, version, actor.getName()); return ApiResponse.ok(null);
  }
  @DeleteMapping("/bindings/{id}") public ApiResponse<Void> deleteBinding(@PathVariable long id, @RequestParam long version, Principal actor) {
    lifecycle.deleteBinding(id, version, actor.getName()); return ApiResponse.ok(null);
  }
  @GetMapping("/datasets") public ApiResponse<List<DatasetView>> datasets(@RequestParam long gameId) { return ApiResponse.ok(catalog.list(gameId)); }
  @PostMapping("/datasets") public ApiResponse<DatasetView> create(@Valid @RequestBody DatasetForm form, Principal actor) { return ApiResponse.ok(catalog.create(form, actor.getName())); }
  @GetMapping("/datasets/{id}/bindings") public ApiResponse<List<BindingView>> bindings(@PathVariable long id) { return ApiResponse.ok(catalog.bindings(id)); }
  @PostMapping("/bindings") public ApiResponse<BindingView> binding(@Valid @RequestBody BindingForm form, Principal actor) { return ApiResponse.ok(catalog.saveBinding(null, form, actor.getName())); }
  @PutMapping("/bindings/{id}") public ApiResponse<BindingView> binding(@PathVariable long id, @Valid @RequestBody BindingForm form, Principal actor) { return ApiResponse.ok(catalog.saveBinding(id, form, actor.getName())); }
  @GetMapping("/datasets/{id}/routes") public ApiResponse<List<RouteView>> routes(@PathVariable long id) { return ApiResponse.ok(routes.list(id)); }
  @PostMapping("/routes") public ApiResponse<RouteView> route(@Valid @RequestBody RouteForm form, Principal actor) { return ApiResponse.ok(routes.save(null, form, actor.getName())); }
  @PutMapping("/routes/{id}") public ApiResponse<RouteView> route(@PathVariable long id, @Valid @RequestBody RouteForm form, Principal actor) { return ApiResponse.ok(routes.save(id, form, actor.getName())); }
  @DeleteMapping("/routes/{id}") public ApiResponse<Void> deleteRoute(@PathVariable long id, @RequestParam long version, Principal actor) {
    routes.delete(id, version, actor.getName()); return ApiResponse.ok(null);
  }
  @PostMapping("/datasets/{id}/resolve") public ApiResponse<Resolution> resolve(@PathVariable long id, @Valid @RequestBody Context context) { return ApiResponse.ok(routes.resolve(id, context)); }
  @GetMapping("/datasets/{id}/grants") public ApiResponse<List<GrantView>> grants(@PathVariable long id) { return ApiResponse.ok(authorization.list(id)); }
  @PostMapping("/grants") public ApiResponse<GrantView> grant(@Valid @RequestBody GrantForm form, Principal actor) { return ApiResponse.ok(authorization.save(form, actor.getName())); }
  @DeleteMapping("/grants/{id}") public ApiResponse<Void> revoke(@PathVariable long id, Principal actor) { authorization.revoke(id, actor.getName()); return ApiResponse.ok(null); }
  @GetMapping("/dimensions") public ApiResponse<List<ProjectDimension>> dimensions(@RequestParam long gameId) { return ApiResponse.ok(contexts.dimensions(gameId)); }
  public record DimensionForm(@Positive long gameId, @NotBlank String kind, @NotBlank String key, @NotBlank String name) {}
  @PostMapping("/dimensions") public ApiResponse<ProjectDimension> dimension(@Valid @RequestBody DimensionForm form) {
    return ApiResponse.ok(contexts.createDimension(form.gameId(), form.kind(), form.key(), form.name()));
  }
}
