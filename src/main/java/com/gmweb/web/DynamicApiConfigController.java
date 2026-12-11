package com.gmweb.web;

import com.gmweb.service.DynamicApiConfigService;
import com.gmweb.service.LifecycleCommandService;
import com.gmweb.service.PageReleaseService;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import java.security.Principal;
import java.util.Map;
import java.util.UUID;

@RestController
@RequestMapping("/api/admin/config")
public class DynamicApiConfigController {
  private final DynamicApiConfigService service;
  private final LifecycleCommandService commands;
  private final com.gmweb.security.AuthorizationService authorization;
  private final com.gmweb.service.DataSourceExecutionService dataSources;
  public DynamicApiConfigController(DynamicApiConfigService service, LifecycleCommandService commands, com.gmweb.security.AuthorizationService authorization, com.gmweb.service.DataSourceExecutionService dataSources) { this.service = service; this.commands = commands; this.authorization=authorization; this.dataSources=dataSources; }
  private void require(Principal p,String permission){ authorization.require(p==null?null:org.springframework.security.core.context.SecurityContextHolder.getContext().getAuthentication(),permission); }
  private String operator(Principal p) { return p == null ? "unknown" : p.getName(); }
  private String key(String supplied, String kind, String action, Long id) { return supplied == null || supplied.isBlank() ? "lifecycle:" + kind + ":" + action + ":" + id + ":" + UUID.randomUUID() : supplied.trim(); }
  private ResponseEntity<ApiResponse<?>> accepted(String kind, String action, String resourceId, String revision, Map<String,Object> payload, String suppliedKey, Principal p) {
    var command = commands.submit(kind, action, resourceId, revision, payload, key(suppliedKey, kind, action, resourceId == null ? 0L : Long.valueOf(resourceId)), operator(p), null);
    return ResponseEntity.accepted().body(ApiResponse.ok(command));
  }
  @GetMapping("/{kind}") public ApiResponse<?> list(@PathVariable String kind, @RequestParam(required=false) String module, Principal p) { require(p,"config:read"); return ApiResponse.ok(service.list(kind, module)); }
  @PostMapping("/{kind}") public ApiResponse<?> create(@PathVariable String kind, @RequestBody Map<String,Object> body, Principal p) { require(p,"config:write"); return ApiResponse.ok(service.save(kind, null, body, operator(p))); }
  @PutMapping("/{kind}/{id}") public ApiResponse<?> update(@PathVariable String kind, @PathVariable Long id, @RequestBody Map<String,Object> body, Principal p) { require(p,"config:write"); return ApiResponse.ok(service.save(kind, id, body, operator(p))); }
  @DeleteMapping("/{kind}/{id}") public ApiResponse<?> delete(@PathVariable String kind, @PathVariable Long id, Principal p) { require(p,"config:write"); service.delete(kind, id, operator(p)); return ApiResponse.ok(Map.of("deleted", true)); }
  @PostMapping("/{kind}/{id}/enable") public ApiResponse<?> enable(@PathVariable String kind, @PathVariable Long id, @RequestParam(defaultValue="true") boolean enabled, Principal p) { require(p,"config:write"); return ApiResponse.ok(service.toggle(kind, id, enabled, operator(p))); }
  @PostMapping("/{kind}/{id}/publish")
  public ResponseEntity<ApiResponse<?>> publish(@PathVariable String kind, @PathVariable Long id,
      @RequestParam(required = false) Long version,
      @RequestHeader(value = "Idempotency-Key", required = false) String idem, Principal p) {
    require(p, "config:release");
    String expected = pageVersion(kind, version);
    return accepted("config", "PUBLISH", String.valueOf(id), expected, Map.of("kind", kind), idem, p);
  }
  @PostMapping("/secret-references/{id}/rotate") public ApiResponse<?> rotateSecret(@PathVariable Long id, @RequestBody Map<String,Object> body, Principal p) { require(p,"secret:rotate"); return ApiResponse.ok(service.rotateSecret(id, body == null ? null : String.valueOf(body.get("reference")), operator(p))); }
  @PostMapping("/data-sources/{id}/test") public ApiResponse<?> testDataSource(@PathVariable Long id, Principal p) { require(p,"datasource:execute"); return ApiResponse.ok(dataSources.testConnection(id, operator(p))); }
  @GetMapping("/data-sources/{id}/health") public ApiResponse<?> dataSourceHealth(@PathVariable Long id, Principal p) { require(p,"config:read"); return ApiResponse.ok(dataSources.health(id)); }
  @PostMapping("/remote-connections/{id}/test") public ApiResponse<?> testConnection(@PathVariable Long id, Principal p) { require(p,"connection:test"); return ApiResponse.ok(service.testConnection(id, operator(p))); }
  @GetMapping("/{kind}/{id}/revisions") public ApiResponse<?> revisions(@PathVariable String kind,@PathVariable Long id,Principal p){require(p,"config:read");return ApiResponse.ok(service.revisions(kind,id));}
  @GetMapping("/{kind}/{id}/diff") public ApiResponse<?> diff(@PathVariable String kind,@PathVariable Long id,@RequestParam long from,@RequestParam long to,Principal p){require(p,"config:read");return ApiResponse.ok(service.diff(kind,id,from,to));}
  @PostMapping("/{kind}/{id}/rollback/{revision}")
  public ResponseEntity<ApiResponse<?>> rollback(@PathVariable String kind, @PathVariable Long id,
      @PathVariable long revision, @RequestParam(required = false) Long version,
      @RequestHeader(value = "Idempotency-Key", required = false) String idem, Principal p) {
    require(p, "config:release");
    String expected = pageVersion(kind, version);
    Map<String, Object> payload = expected == null ? Map.of("kind", kind, "revision", revision)
        : Map.of("kind", kind, "revision", revision, "version", expected);
    return accepted("config", "ROLLBACK", String.valueOf(id), String.valueOf(revision), payload, idem, p);
  }

  @GetMapping("/{kind}/{id}/releases/{commandId}")
  public ApiResponse<ReleaseStatus> releaseStatus(@PathVariable String kind, @PathVariable Long id,
      @PathVariable long commandId, Principal p) {
    require(p, "config:release");
    var command = commands.getConfigRelease(kind, id, commandId);
    return ApiResponse.ok(new ReleaseStatus(command.getId(), command.getStatus(), command.getLastError()));
  }

  private static String pageVersion(String kind, Long version) {
    if (version == null || !PageReleaseService.KIND.equals(kind)) return null;
    if (version < 0) throw new IllegalArgumentException("页面草稿版本无效");
    return String.valueOf(version);
  }

  public record ReleaseStatus(long id, String status, String lastError) {}
  @PostMapping("/{kind}/{id}/canary") public ResponseEntity<ApiResponse<?>> canary(@PathVariable String kind,@PathVariable Long id,@RequestParam long revision,@RequestParam int percent,@RequestHeader(value="Idempotency-Key", required=false) String idem,Principal p){require(p,"config:release");return accepted("config","CANARY",String.valueOf(id),String.valueOf(revision),Map.of("kind",kind,"revision",revision,"percent",percent),idem,p);}
}
