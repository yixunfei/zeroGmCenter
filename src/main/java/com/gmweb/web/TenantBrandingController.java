package com.gmweb.web;

import com.gmweb.service.TenantBrandingService;
import com.gmweb.service.LifecycleCommandService;
import com.gmweb.security.AuthorizationService;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.bind.annotation.*;
import java.security.Principal;
import java.util.Map;
import java.util.UUID;

@RestController @RequestMapping("/api")
public class TenantBrandingController {
  private final TenantBrandingService service; private final LifecycleCommandService commands; private final AuthorizationService authorization;
  public TenantBrandingController(TenantBrandingService s,LifecycleCommandService c,AuthorizationService a){service=s;commands=c;authorization=a;}
  private void require(String p){authorization.require(SecurityContextHolder.getContext().getAuthentication(),p);}
  private String actor(Principal p){return p==null?"system":p.getName();}
  private ResponseEntity<ApiResponse<?>> accepted(String action,long revision,String supplied,Principal p){String key=supplied==null||supplied.isBlank()?"lifecycle:branding:"+action+":"+revision+":"+UUID.randomUUID():supplied.trim();var c=commands.submit("branding",action,String.valueOf(revision),String.valueOf(revision),Map.of("revision",revision),key,actor(p),null);return ResponseEntity.accepted().body(ApiResponse.ok(c));}
  @GetMapping("/branding") public ApiResponse<?> publicBranding(){return ApiResponse.ok(service.published());}
  @GetMapping("/admin/tenant/branding") public ApiResponse<?> branding(Principal p){require("branding:read");return ApiResponse.ok(service.published());}
  @GetMapping("/admin/tenant/branding/draft") public ApiResponse<?> draft(Principal p){require("branding:read");return ApiResponse.ok(service.draft());}
  @PutMapping("/admin/tenant/branding/draft") public ApiResponse<?> save(@RequestBody Map<String,Object> body,@RequestParam(required=false) Long baseRevision,Principal p){require("branding:write");return ApiResponse.ok(service.saveDraft(body,actor(p),baseRevision));}
  @GetMapping("/admin/tenant/branding/revisions") public ApiResponse<?> history(Principal p){require("branding:read");return ApiResponse.ok(service.history());}
  @GetMapping("/admin/tenant/branding/diff") public ApiResponse<?> diff(@RequestParam long from,@RequestParam long to,Principal p){require("branding:read");return ApiResponse.ok(service.diff(from,to));}
  @PostMapping("/admin/tenant/branding/revisions/{revision}/publish") public ResponseEntity<ApiResponse<?>> publish(@PathVariable long revision,@RequestHeader(value="Idempotency-Key",required=false) String idem,Principal p){require("branding:release");return accepted("PUBLISH",revision,idem,p);}
  @PostMapping("/admin/tenant/branding/revisions/{revision}/rollback") public ResponseEntity<ApiResponse<?>> rollback(@PathVariable long revision,@RequestHeader(value="Idempotency-Key",required=false) String idem,Principal p){require("branding:release");return accepted("ROLLBACK",revision,idem,p);}
}
