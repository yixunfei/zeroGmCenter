package com.gmweb.web;

import com.gmweb.model.QueryDefinition;
import com.gmweb.model.SavedView;
import com.gmweb.security.AuthorizationService;
import com.gmweb.service.QueryEngineService;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.bind.annotation.*;

import java.security.Principal;
import java.util.*;

/** Declarative query API (roadmap 4.3 / QUERY-001). */
@RestController
@RequestMapping("/api/queries")
public class QueryController {
  private final QueryEngineService queries;
  private final AuthorizationService authorization;

  public QueryController(QueryEngineService queries, AuthorizationService authorization) {
    this.queries = queries;
    this.authorization = authorization;
  }

  private void require(String permission) {
    authorization.require(SecurityContextHolder.getContext().getAuthentication(), permission);
  }

  private String actor(Principal principal) {
    return principal == null ? "system" : principal.getName();
  }

  @GetMapping("/catalog")
  public ApiResponse<List<Map<String, Object>>> catalog() {
    require("query:read");
    return ApiResponse.ok(queries.catalog());
  }


  @GetMapping("/definitions")
  public ApiResponse<List<QueryDefinition>> definitions() {
    require("query:read");
    return ApiResponse.ok(queries.definitions());
  }

  @PostMapping("/definitions")
  public ApiResponse<QueryDefinition> saveDefinition(@RequestBody Map<String, Object> body, Principal principal) {
    require("query:manage");
    return ApiResponse.ok(queries.saveDefinition(body, actor(principal)));
  }

  @PostMapping("/definitions/{id}/publish")
  public ApiResponse<QueryDefinition> publish(@PathVariable long id, Principal principal) {
    require("query:manage");
    return ApiResponse.ok(queries.publishDefinition(id, actor(principal)));
  }

  @GetMapping("/{queryKey}/explain")
  public ApiResponse<Map<String, Object>> explain(@PathVariable String queryKey) {
    require("query:read");
    return ApiResponse.ok(queries.explain(queryKey));
  }

  @PostMapping("/{queryKey}/run")
  public ApiResponse<QueryEngineService.QueryPage> run(@PathVariable String queryKey,
      @RequestBody(required = false) Map<String, Object> body) {
    require("query:read");
    return ApiResponse.ok(queries.run(queryKey, body == null ? Map.of() : body));
  }

  @GetMapping("/{queryKey}/views")
  public ApiResponse<List<SavedView>> views(@PathVariable String queryKey) {
    require("query:read");
    return ApiResponse.ok(queries.views(queryKey));
  }

  @PostMapping("/{queryKey}/views")
  public ApiResponse<SavedView> saveView(@PathVariable String queryKey, @RequestBody Map<String, Object> body,
      @RequestParam(defaultValue = "false") boolean shared, Principal principal) {
    require("query:read");
    return ApiResponse.ok(queries.saveView(queryKey, body, shared, actor(principal)));
  }
}
