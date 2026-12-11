package com.gmweb.web;

import com.gmweb.model.AdminMfaFactor;
import com.gmweb.model.DecryptionGrant;
import com.gmweb.model.FieldPolicy;
import com.gmweb.security.AuthorizationService;
import com.gmweb.security.MfaStepUpPolicy;
import com.gmweb.service.AnomalyDetectionService;
import com.gmweb.service.FieldPolicyService;
import com.gmweb.service.MfaService;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.bind.annotation.*;

import java.security.Principal;
import java.util.*;

/** Field-level governance and administrator MFA API (roadmap 4.8 / SEC-001). */
@RestController
@RequestMapping("/api/security")
public class SecurityGovernanceController {
  private final FieldPolicyService fieldPolicies;
  private final MfaService mfa;
  private final AnomalyDetectionService anomalies;
  private final AuthorizationService authorization;
  private final MfaStepUpPolicy stepUp;

  public SecurityGovernanceController(FieldPolicyService fieldPolicies, MfaService mfa,
      AnomalyDetectionService anomalies, AuthorizationService authorization, MfaStepUpPolicy stepUp) {
    this.fieldPolicies = fieldPolicies;
    this.mfa = mfa;
    this.anomalies = anomalies;
    this.authorization = authorization;
    this.stepUp = stepUp;
  }

  private void require(String permission) {
    authorization.require(SecurityContextHolder.getContext().getAuthentication(), permission);
  }

  private String actor(Principal principal) {
    return principal == null ? "system" : principal.getName();
  }

  // ---------------------------------------------------------------- field policies

  @GetMapping("/fields")
  public ApiResponse<List<FieldPolicy>> fields(@RequestParam(required = false) String resourceKind) {
    require("field:policy");
    return ApiResponse.ok(fieldPolicies.policies(resourceKind));
  }

  @PutMapping("/fields")
  public ApiResponse<FieldPolicy> saveField(@RequestBody Map<String, Object> body, Principal principal) {
    require("field:policy");
    return ApiResponse.ok(fieldPolicies.save(body, actor(principal)));
  }

  @GetMapping("/decryption-grants")
  public ApiResponse<List<DecryptionGrant>> grants() {
    require("field:decrypt");
    return ApiResponse.ok(fieldPolicies.grants());
  }

  @PostMapping("/decryption-grants")
  public ApiResponse<DecryptionGrant> requestGrant(@RequestBody Map<String, Object> body, Principal principal) {
    require("field:decrypt");
    return ApiResponse.ok(fieldPolicies.requestGrant(
        Objects.toString(body.get("resourceKind"), null),
        Objects.toString(body.get("resourceId"), null),
        Objects.toString(body.get("fieldName"), null),
        Objects.toString(body.get("reason"), null),
        actor(principal)));
  }

  @PostMapping("/decryption-grants/{id}/approve")
  public ApiResponse<DecryptionGrant> approveGrant(@PathVariable long id, Principal principal) {
    require("field:decrypt:approve");
    stepUp.requireRecent();
    return ApiResponse.ok(fieldPolicies.decideGrant(id, true, actor(principal)));
  }

  @PostMapping("/decryption-grants/{id}/reject")
  public ApiResponse<DecryptionGrant> rejectGrant(@PathVariable long id, Principal principal) {
    require("field:decrypt:approve");
    return ApiResponse.ok(fieldPolicies.decideGrant(id, false, actor(principal)));
  }

  // ------------------------------------------------------------------------- MFA

  @GetMapping("/mfa")
  public ApiResponse<Map<String, Object>> mfaStatus() {
    require("mfa:manage");
    Map<String, Object> result = new LinkedHashMap<>();
    result.put("required", mfa.isRequired());
    result.put("active", mfa.hasActiveFactor());
    result.put("recoveryCodesRemaining", mfa.remainingRecoveryCodes());
    result.put("factors", mfa.factors());
    return ApiResponse.ok(result);
  }

  @PostMapping("/mfa/enroll")
  public ApiResponse<Map<String, Object>> enroll(@RequestBody(required = false) Map<String, Object> body,
      Principal principal) {
    require("mfa:manage");
    String factorType = body == null ? "TOTP" : Objects.toString(body.get("factorType"), "TOTP");
    String label = body == null ? null : Objects.toString(body.get("label"), null);
    var enrollment = mfa.enroll(factorType, label, actor(principal));
    Map<String, Object> result = new LinkedHashMap<>();
    result.put("factorType", enrollment.factorType());
    result.put("secretReference", enrollment.reference());
    result.put("otpauthUri", enrollment.otpauthUri());
    result.put("factorId", enrollment.factor().getId());
    return ApiResponse.ok(result);
  }

  @PostMapping("/mfa/confirm")
  public ApiResponse<AdminMfaFactor> confirm(@RequestBody Map<String, Object> body, Principal principal) {
    require("mfa:manage");
    return ApiResponse.ok(mfa.confirm(Objects.toString(body.get("factorType"), "TOTP"),
        Objects.toString(body.get("code"), null), actor(principal)));
  }

  @PostMapping("/mfa/disable")
  public ApiResponse<AdminMfaFactor> disable(@RequestBody Map<String, Object> body, Principal principal) {
    require("mfa:manage");
    return ApiResponse.ok(mfa.disable(Objects.toString(body.get("factorType"), "TOTP"),
        Objects.toString(body.get("code"), null), actor(principal)));
  }

  @PostMapping("/mfa/recovery-codes")
  public ResponseEntity<ApiResponse<Map<String, Object>>> replaceRecoveryCodes(
      @RequestBody Map<String, Object> body, Principal principal) {
    require("mfa:manage");
    List<String> codes = mfa.replaceRecoveryCodes(Objects.toString(body.get("code"), null), actor(principal));
    return ResponseEntity.ok().cacheControl(CacheControl.noStore())
        .body(ApiResponse.ok(Map.of("codes", codes)));
  }

  @PostMapping("/mfa/recovery-codes/revoke")
  public ApiResponse<Void> revokeRecoveryCodes(@RequestBody Map<String, Object> body, Principal principal) {
    require("mfa:manage");
    mfa.revokeRecoveryCodes(Objects.toString(body.get("code"), null), actor(principal));
    return ApiResponse.ok(null);
  }

  // -------------------------------------------------------------------- anomalies

  @GetMapping("/anomalies")
  public ApiResponse<List<AnomalyDetectionService.Signal>> anomalies(@RequestParam(defaultValue = "24") int hours) {
    require("anomaly:read");
    return ApiResponse.ok(anomalies.scan(hours));
  }
}
