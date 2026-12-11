package com.gmweb.web;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import java.util.Map;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.security.web.csrf.CsrfToken;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/auth/oidc")
@ConditionalOnProperty(name = "app.auth.oidc.enabled", havingValue = "true")
class OidcChallengeController {
  record Finish(@NotBlank @Size(max = 128) String code) {}

  private final OidcBrowserFlow flow;

  OidcChallengeController(OidcBrowserFlow flow) {
    this.flow = flow;
  }

  @GetMapping("/challenge")
  ResponseEntity<ApiResponse<Map<String, String>>> challenge(HttpServletRequest request) {
    flow.requireChallenge(request);
    var csrf = (CsrfToken) request.getAttribute(CsrfToken.class.getName());
    return ResponseEntity.ok().cacheControl(CacheControl.noStore())
        .body(ApiResponse.ok(Map.of("header", csrf.getHeaderName(), "token", csrf.getToken())));
  }

  @PostMapping("/finish")
  ResponseEntity<ApiResponse<AuthSessionResponses.LoginResponse>> finish(@Valid @RequestBody Finish body,
      HttpServletRequest request, HttpServletResponse response) {
    return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(flow.complete(request, response, body.code()));
  }
}
