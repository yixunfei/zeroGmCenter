package com.gmweb.routing;

import com.gmweb.datasource.DataContract.Field;
import com.gmweb.datasource.DataContract.ReadResult;
import com.gmweb.questions.QuestionService;
import com.gmweb.routing.RoutingContract.*;
import com.gmweb.web.ApiResponse;
import com.gmweb.web.DiagnosedResponse;
import jakarta.validation.Valid;
import java.security.Principal;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.web.bind.annotation.*;

@RestController @RequestMapping("/api/data-platform/read")
public class DatasetQueryController {
  private final DatasetCatalogService catalog;
  private final DatasetAuthorization authorization;
  private final DatasetQueryService queries;
  private final RoutingContextService contexts;
  private final DatasetQueryPlanner planner;
  private final DatasetFieldAccess fields;
  private final DatasetRoutingService routing;
  private final QuestionService questions;
  public DatasetQueryController(DatasetCatalogService catalog, DatasetAuthorization authorization, DatasetQueryService queries,
      RoutingContextService contexts, DatasetQueryPlanner planner, DatasetFieldAccess fields, DatasetRoutingService routing,
      QuestionService questions) {
    this.catalog = catalog; this.authorization = authorization; this.queries = queries;
    this.contexts = contexts;
    this.planner = planner; this.fields = fields; this.routing = routing; this.questions = questions;
  }
  @GetMapping("/options")
  @org.springframework.security.access.prepost.PreAuthorize("@authorizationService.has(authentication, 'query:read')")
  public ApiResponse<?> options(@RequestParam long gameId) {
    if (authorization.hasConfigurationRead()) return ApiResponse.ok(contexts.options(gameId));
    var granted = authorization.workspaceScopes(gameId).get(gameId);
    if (granted == null) throw new AccessDeniedException("当前账号没有此游戏的数据集授权");
    return ApiResponse.ok(contexts.options(gameId, granted));
  }
  @GetMapping("/workspace-games")
  @org.springframework.security.access.prepost.PreAuthorize("@authorizationService.has(authentication, 'query:read')")
  public ApiResponse<List<RoutingContextService.GameOption>> workspaceGames(
      @RequestParam(defaultValue = "false") boolean includeReports) {
    var games = new HashSet<>(authorization.workspaceScopes(null).keySet());
    if (includeReports) games.addAll(questions.visibleGames());
    return ApiResponse.ok(contexts.gameOptions(games));
  }
  @PostMapping("/catalog") public ApiResponse<List<DatasetView>> catalog(@RequestParam long gameId, @RequestBody Context context) {
    return ApiResponse.ok(catalog.list(gameId).stream().filter(dataset -> authorization.readable(dataset.id(), context))
        .map(dataset -> new DatasetView(dataset.id(), dataset.gameId(), dataset.key(), dataset.name(),
            queryFields(dataset, context), dataset.version())).toList());
  }

  private List<Field> queryFields(DatasetView dataset, Context context) {
    List<Field> visible = fields.queryFields(dataset.id(), dataset.fields());
    if (visible.stream().noneMatch(Field::filterOnly)) return visible;
    var scopes = new HashMap<String, List<String>>();
    try {
      Resolution resolved = routing.resolve(dataset.id(), context);
      if (resolved.binding() != null) resolved.binding().mapping().forEach(field -> scopes.put(field.logical(), field.nestedPaths()));
    } catch (IllegalArgumentException | IllegalStateException unavailable) {
      // Keep the catalog available; plan/preview reports the routing error for the chosen dataset.
    }
    var aliases = new HashMap<String, String>();
    return visible.stream().map(field -> {
      var paths = scopes.getOrDefault(field.name(), List.of()).stream()
          .map(path -> aliases.computeIfAbsent(path, unused -> "数组 " + (aliases.size() + 1))).toList();
      return new Field(field.name(), field.type(), field.nativeType(), field.nullable(), field.filterOnly(), paths);
    }).toList();
  }
  @PostMapping("/{id}/plan") public ApiResponse<PreviewPlan> plan(@PathVariable long id, @Valid @RequestBody PreviewRequest request) {
    return ApiResponse.ok(planner.prepare(id, request).summary());
  }
  @PostMapping("/{id}/drilldown")
  public ApiResponse<ReadResult> drilldown(@PathVariable long id, @Valid @RequestBody Drilldown request, Principal actor) {
    return ApiResponse.ok(queries.drilldown(id, request.definition(), null, request.group(), request.drilldownToken(), actor.getName()));
  }
  /**
   * H07-QUERY-DIAGNOSTICS-MOUNT-SINGLE-TARGET (R1): the success path mounts the caller-safe single-target
   * diagnostics document next to the unchanged envelope (mount design §4.1, chain 1; M-1/M-2/M-7: exactly one
   * factory call on the already-held {@link ReadResult}, the assembly is a pure addition). The failure chain is
   * deliberately NOT wired (E-5: no typed fact object exists there) - exceptions keep bubbling to the global
   * {@code OperationExceptionHandler} with their accepted shapes and never fabricate a ReadResult.
   */
  @PostMapping("/{id}/preview") public DiagnosedResponse<ReadResult> read(@PathVariable long id,
      @Valid @RequestBody PreviewRequest request, @RequestParam(defaultValue = "false") boolean refresh,
      Principal actor) {
    ReadResult result = queries.read(id, request, actor.getName(), refresh);
    return DiagnosedResponse.attach(ApiResponse.ok(result), QueryDiagnosticsFactory.forSingleTarget(result));
  }
}
