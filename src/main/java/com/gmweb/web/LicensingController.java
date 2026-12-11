package com.gmweb.web;

import com.gmweb.model.Entitlement;
import com.gmweb.model.LicenseKey;
import com.gmweb.security.AuthorizationService;
import com.gmweb.service.BillingService;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.bind.annotation.*;

import java.security.Principal;
import java.time.Instant;
import java.util.*;

/** Plans, license, entitlement and usage API (roadmap 4.10 / BILL-001). */
@RestController
@RequestMapping("/api/admin/licensing")
public class LicensingController {
  private final BillingService billing;
  private final AuthorizationService authorization;

  public LicensingController(BillingService billing, AuthorizationService authorization) {
    this.billing = billing;
    this.authorization = authorization;
  }

  private void require(String permission) {
    authorization.require(SecurityContextHolder.getContext().getAuthentication(), permission);
  }

  private String actor(Principal principal) {
    return principal == null ? "system" : principal.getName();
  }

  @GetMapping("/entitlements")
  public ApiResponse<List<Entitlement>> entitlements() {
    require("billing:read");
    return ApiResponse.ok(billing.entitlements());
  }

  @PostMapping("/plans")
  public ApiResponse<List<Entitlement>> applyPlan(@RequestBody Map<String, Object> body, Principal principal) {
    require("billing:manage");
    return ApiResponse.ok(billing.applyPlan(Objects.toString(body.get("planKey"), null), actor(principal)));
  }

  @PostMapping("/add-ons")
  public ApiResponse<Entitlement> addOn(@RequestBody Map<String, Object> body, Principal principal) {
    require("billing:manage");
    Long limit = body.get("limit") == null ? null : Long.parseLong(String.valueOf(body.get("limit")));
    Instant expiry = body.get("expiresAt") == null ? null : Instant.parse(String.valueOf(body.get("expiresAt")));
    return ApiResponse.ok(billing.grantAddOn(Objects.toString(body.get("featureKey"), null), limit, expiry,
        actor(principal)));
  }

  @GetMapping("/usage")
  public ApiResponse<Map<String, Object>> usage(@RequestParam(defaultValue = "30") int days) {
    require("billing:read");
    return ApiResponse.ok(billing.usageSummary(days));
  }

  @GetMapping("/usage/reconciliation")
  public ApiResponse<List<Map<String, Object>>> reconciliation(@RequestParam(defaultValue = "30") int days) {
    require("billing:read");
    return ApiResponse.ok(billing.reconciliation(days));
  }

  @PostMapping("/usage")
  public ApiResponse<Void> usage(@RequestBody Map<String, Object> body) {
    require("billing:manage");
    billing.recordUsage(Objects.toString(body.get("usageKey"), null),
        Long.parseLong(String.valueOf(body.getOrDefault("quantity", 1))),
        Objects.toString(body.get("reference"), null));
    return ApiResponse.ok(null);
  }

  @GetMapping("/licenses")
  public ApiResponse<List<LicenseKey>> licenses() {
    require("billing:read");
    return ApiResponse.ok(billing.licenseList());
  }

  @PostMapping("/licenses")
  public ApiResponse<LicenseKey> issue(@RequestBody Map<String, Object> body, Principal principal) {
    require("billing:manage");
    return ApiResponse.ok(billing.issueLicense(Objects.toString(body.get("planKey"), null),
        Objects.toString(body.get("edition"), null), Integer.parseInt(String.valueOf(body.getOrDefault("seats", 0))),
        Integer.parseInt(String.valueOf(body.getOrDefault("validDays", 365))), actor(principal)));
  }

  @PostMapping("/licenses/verify")
  public ApiResponse<Map<String, Object>> verify(@RequestBody Map<String, Object> body) {
    require("billing:read");
    return ApiResponse.ok(billing.verifyLicense(Objects.toString(body.get("licenseKey"), null)));
  }

  @PostMapping("/licenses/{id}/revoke")
  public ApiResponse<LicenseKey> revoke(@PathVariable long id, Principal principal) {
    require("billing:manage");
    return ApiResponse.ok(billing.revokeLicense(id, actor(principal)));
  }
}
