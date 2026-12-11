package com.gmweb.web;

import com.gmweb.config.OidcSettings;
import com.gmweb.security.AuthorizationService;
import com.gmweb.security.MfaStepUpPolicy;
import com.gmweb.service.OidcAccountLinks;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;
import java.util.List;
import java.util.Map;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;

@RestController
class OidcAccountsController {
  record LinkRequest(@Positive long userId, @NotBlank @Size(max = 255) String subject) {}

  private final OidcAccountLinks links;
  private final OidcSettings settings;
  private final AuthorizationService authorization;
  private final MfaStepUpPolicy mfa;

  OidcAccountsController(OidcAccountLinks links, OidcSettings settings, AuthorizationService authorization, MfaStepUpPolicy mfa) {
    this.links = links;
    this.settings = settings;
    this.authorization = authorization;
    this.mfa = mfa;
  }

  @GetMapping("/api/auth/oidc/status")
  ApiResponse<Map<String, Object>> status() {
    return ApiResponse.ok(settings.isEnabled()
        ? Map.of("enabled", true, "providerName", settings.getProviderName()) : Map.of("enabled", false));
  }

  @GetMapping("/api/security/oidc/links")
  ApiResponse<List<OidcAccountLinks.View>> list(Authentication authentication) {
    requireManagement(authentication);
    return ApiResponse.ok(links.list());
  }

  @PostMapping("/api/security/oidc/links")
  ApiResponse<OidcAccountLinks.View> bind(@Valid @RequestBody LinkRequest request, Authentication authentication) {
    requireManagement(authentication);
    mfa.requireRecent();
    return ApiResponse.ok(links.bind(request.userId(), request.subject(), authentication.getName()));
  }

  @PostMapping("/api/security/oidc/links/{id}/revoke")
  ApiResponse<OidcAccountLinks.View> revoke(@PathVariable long id, Authentication authentication) {
    requireManagement(authentication);
    mfa.requireRecent();
    return ApiResponse.ok(links.revoke(id, authentication.getName()));
  }

  private void requireManagement(Authentication authentication) {
    if (!authorization.hasResourcePermission(authentication, "sso:manage", null, null, null))
      throw new AccessDeniedException("Missing OIDC management permission");
  }
}
