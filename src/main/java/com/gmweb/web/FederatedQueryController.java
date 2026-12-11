package com.gmweb.web;

import com.gmweb.security.AuthorizationService;
import com.gmweb.service.FederatedQueryService;
import java.util.Map;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/self-service/federated")
public class FederatedQueryController {
 private final FederatedQueryService service; private final AuthorizationService authorization;
 public FederatedQueryController(FederatedQueryService service,AuthorizationService authorization){this.service=service;this.authorization=authorization;}
 private void require(String p){authorization.require(SecurityContextHolder.getContext().getAuthentication(),p);}
 @PostMapping("/preview") public ApiResponse<Map<String,Object>> preview(@RequestBody Map<String,Object>b){require("query:read");return ApiResponse.ok(service.preview(b));}
 @PostMapping("/run") public ApiResponse<Map<String,Object>> run(@RequestBody Map<String,Object>b){require("query:read");return ApiResponse.ok(service.run(b));}
}
