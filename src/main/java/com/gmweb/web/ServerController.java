package com.gmweb.web;

import com.gmweb.model.Zone;
import com.gmweb.security.AuthorizationService;
import com.gmweb.service.ServerStatusService;
import com.gmweb.service.ServerStatusProbe;
import com.gmweb.service.ServerBindingConnectivity;
import com.gmweb.service.ServerImportService;
import com.gmweb.service.ZoneOptions;
import com.gmweb.service.ZoneMaintenanceWindow;
import java.security.Principal;
import java.util.List;
import java.util.Map;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/servers")
public class ServerController {
  private final ServerStatusService servers; private final ServerStatusProbe probe; private final AuthorizationService authorization;
  private final ServerBindingConnectivity connectivity;
  private final ZoneOptions options;
  private final ServerImportService imports;
  public ServerController(ServerStatusService servers,ServerStatusProbe probe,AuthorizationService authorization,
      ServerBindingConnectivity connectivity, ZoneOptions options, ServerImportService imports) {
    this.servers=servers;this.probe=probe;this.authorization=authorization;this.connectivity=connectivity;this.options=options;
    this.imports=imports;
  }
  private void require(String p){authorization.require(SecurityContextHolder.getContext().getAuthentication(),p);} private String actor(Principal p){return p==null?"system":p.getName();}
  @GetMapping public ApiResponse<List<Zone>> list(@RequestParam(required=false)Long gameId,@RequestParam(required=false)Long environmentId){require("config:read");return ApiResponse.ok(servers.list(gameId,environmentId));}
  @GetMapping("/options")
  public ApiResponse<List<ZoneOptions.Option>> options(@RequestParam(defaultValue = "") String search, Authentication actor) {
    return ApiResponse.ok(options.search(search, actor));
  }
  @GetMapping("/{id}") public ApiResponse<Zone> get(@PathVariable long id){require("config:read");return ApiResponse.ok(servers.get(id));}
  @PostMapping public ApiResponse<Zone> create(@RequestBody Map<String,Object>b,Principal p){require("config:write");return ApiResponse.ok(servers.save(null,b,actor(p)));}
  @PostMapping("/imports/preview")
  public ApiResponse<ServerImportService.Preview> previewImport(@RequestBody ServerImportService.Draft draft,
      Authentication actor) {
    return ApiResponse.ok(imports.preview(draft, actor));
  }
  @PostMapping("/imports")
  public ApiResponse<ServerImportService.Result> applyImport(@RequestBody ServerImportService.Confirmation confirmation,
      Authentication actor) {
    return ApiResponse.ok(imports.apply(confirmation, actor));
  }
  @PutMapping("/{id}") public ApiResponse<Zone> update(@PathVariable long id,@RequestBody Map<String,Object>b,Principal p){require("config:write");return ApiResponse.ok(servers.save(id,b,actor(p)));}
  @PostMapping("/{id}/maintenance-window/preview")
  public ApiResponse<ZoneMaintenanceWindow.Preview> maintenancePlan(@PathVariable long id,
      @RequestBody ZoneMaintenanceWindow.Draft draft) {
    return ApiResponse.ok(servers.maintenancePlan(id, draft));
  }
  @PutMapping("/{id}/maintenance-window")
  public ApiResponse<ZoneMaintenanceWindow.View> saveMaintenance(@PathVariable long id,
      @RequestBody ZoneMaintenanceWindow.Change change, Principal principal) {
    if (change.window() == null) throw new IllegalArgumentException("请提供维护窗口");
    return ApiResponse.ok(servers.saveMaintenance(id, change, actor(principal)));
  }
  @DeleteMapping("/{id}/maintenance-window")
  public ApiResponse<ZoneMaintenanceWindow.View> clearMaintenance(@PathVariable long id, @RequestParam long version,
      Principal principal) {
    return ApiResponse.ok(servers.saveMaintenance(id, new ZoneMaintenanceWindow.Change(version, null), actor(principal)));
  }
  @PostMapping("/{id}/bindings/preview") public ApiResponse<ServerStatusService.BindingPlan> bindingPlan(@PathVariable long id,
      @RequestBody Map<String, Object> input) {
    require("config:write");
    return ApiResponse.ok(servers.bindingPlan(id, input));
  }
  @PostMapping("/{id}/bindings/check") public ApiResponse<ServerBindingConnectivity.Report> bindingCheck(@PathVariable long id,
      @RequestBody ServerBindingConnectivity.Request input, Authentication actor) {
    return ApiResponse.ok(connectivity.check(id, input, actor));
  }
  @PostMapping("/{id}/status") public ApiResponse<Zone> status(@PathVariable long id,@RequestBody Map<String,Object>b,Principal p){require("config:release");return ApiResponse.ok(servers.changeStatus(id,String.valueOf(b.get("status")),actor(p)));}
  @PostMapping("/{id}/recommend") public ApiResponse<Zone> recommend(@PathVariable long id,@RequestParam(defaultValue="true")boolean value,Principal p){require("config:release");return ApiResponse.ok(servers.recommend(id,value,actor(p)));}
  @PostMapping("/{id}/order") public ApiResponse<Zone> order(@PathVariable long id,@RequestBody Map<String,Object>b,Principal p){require("config:write");return ApiResponse.ok(servers.order(id,Integer.parseInt(String.valueOf(b.get("sortOrder"))),actor(p)));}
  @PostMapping("/{id}/health")
  public ApiResponse<Map<String, Object>> health(@PathVariable long id, Authentication actor) {
    return ApiResponse.ok(probe.check(id, actor));
  }
  @PostMapping("/{id}/enable") public ApiResponse<Zone> enable(@PathVariable long id,@RequestParam(defaultValue="true")boolean enabled,Principal p){require("config:write");return ApiResponse.ok(servers.toggle(id,enabled,actor(p)));}
  @DeleteMapping("/{id}") public ApiResponse<Void> delete(@PathVariable long id,Principal p){require("config:write");servers.delete(id,actor(p));return ApiResponse.ok(null);}
}
