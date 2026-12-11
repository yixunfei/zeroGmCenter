package com.gmweb.web;

import com.gmweb.model.QueryDefinition;
import com.gmweb.model.SavedView;
import com.gmweb.security.AuthorizationService;
import com.gmweb.service.SelfServiceQueryService;
import com.gmweb.service.QueryEngineService;
import java.security.Principal;
import java.util.*;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/self-service/queries")
public class SelfServiceQueryController {
 private final SelfServiceQueryService service; private final AuthorizationService authorization;
 public SelfServiceQueryController(SelfServiceQueryService service,AuthorizationService authorization){this.service=service;this.authorization=authorization;}
 private void require(String permission){authorization.require(SecurityContextHolder.getContext().getAuthentication(),permission);} private String actor(Principal p){return p==null?"system":p.getName();}
 @GetMapping("/catalog") public ApiResponse<List<Map<String,Object>>> catalog(){require("query:read");return ApiResponse.ok(service.catalog());}
 @GetMapping public ApiResponse<List<QueryDefinition>> definitions(){require("query:read");return ApiResponse.ok(service.definitions());}
 @PostMapping("/{key}/run") public ApiResponse<QueryEngineService.QueryPage> run(@PathVariable String key,@RequestBody(required=false)Map<String,Object>b){require("query:read");return ApiResponse.ok(service.run(key,b==null?Map.of():b));}
 @GetMapping("/{key}/views") public ApiResponse<List<SavedView>> views(@PathVariable String key){require("query:read");return ApiResponse.ok(service.views(key));}
 @PostMapping("/{key}/views") public ApiResponse<SavedView> saveView(@PathVariable String key,@RequestBody Map<String,Object>b,@RequestParam(defaultValue="false")boolean shared,Principal p){require("query:read");return ApiResponse.ok(service.saveView(key,b,shared,actor(p)));}
 @DeleteMapping("/views/{id}") public ApiResponse<Void> deleteView(@PathVariable long id,Principal p){require("query:read");service.deleteView(id,actor(p));return ApiResponse.ok(null);}
 @PostMapping("/{key}/export") public ApiResponse<com.gmweb.model.ExportJob> export(@PathVariable String key,@RequestBody(required=false)Map<String,Object>b,Principal p){require("export:request");return ApiResponse.ok(service.export(key,b==null?Map.of():b,actor(p)));}
}
