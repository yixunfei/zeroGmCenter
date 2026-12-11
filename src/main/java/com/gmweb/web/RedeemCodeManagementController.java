package com.gmweb.web;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.gmweb.model.RedeemCodeBatch;
import com.gmweb.security.AuthorizationService;
import com.gmweb.security.MfaStepUpPolicy;
import com.gmweb.service.RedeemCodeExportService;
import com.gmweb.service.RedeemCodeManagementService;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/redeem-codes")
public class RedeemCodeManagementController {
  private final RedeemCodeManagementService service;
  private final RedeemCodeExportService exports;
  private final AuthorizationService authorization;
  private final RedeemBatchScope scope;
  private final ObjectMapper mapper;
  private final MfaStepUpPolicy mfa;

  RedeemCodeManagementController(RedeemCodeManagementService service, RedeemCodeExportService exports,
      AuthorizationService authorization, RedeemBatchScope scope, ObjectMapper mapper, MfaStepUpPolicy mfa) {
    this.service = service;
    this.exports = exports;
    this.authorization = authorization;
    this.scope = scope;
    this.mapper = mapper;
    this.mfa = mfa;
  }

  @GetMapping("/batches")
  public ApiResponse<List<RedeemCodeBatch>> list(@RequestParam(required = false) String status, Authentication auth) {
    authorization.require(auth, "redeem:manage");
    Map<Long, Boolean> allowed = new HashMap<>();
    return ApiResponse.ok(service.listBatches(status).stream()
        .filter(batch -> batch.getGameEnvironmentId() == null
            || allowed.computeIfAbsent(batch.getGameEnvironmentId(), id -> scope.visible(auth, "redeem:manage", batch)))
        .toList());
  }

  @PostMapping("/batches/preview")
  public ApiResponse<Map<String, Object>> preview(@RequestBody Map<String, Object> body, Authentication auth) {
    return ApiResponse.ok(service.preview(body, issuance(auth, body)));
  }

  @PostMapping("/batches")
  public ApiResponse<RedeemCodeBatch> create(@RequestBody Map<String, Object> body,
      @RequestHeader("Idempotency-Key") String key, Authentication auth) {
    Long environmentId = issuance(auth, body);
    return ApiResponse.ok(service.create(body, key, auth.getName(), environmentId));
  }

  @PostMapping("/batches/import/preview")
  public ApiResponse<Map<String, Object>> importPreview(@RequestBody Map<String, Object> body, Authentication auth) {
    return ApiResponse.ok(service.previewImport(body, issuance(auth, metadata(body))));
  }

  @PostMapping(value = "/batches/import", consumes = "application/json")
  public ApiResponse<RedeemCodeBatch> importCsv(@RequestBody Map<String, Object> body,
      @RequestHeader("Idempotency-Key") String key, Authentication auth) {
    Map<String, Object> metadata = metadata(body);
    String csv = Objects.toString(body.get("csv"), "");
    Long environmentId = issuance(auth, metadata);
    return ApiResponse.ok(service.importCsv(metadata, csv, key, auth.getName(), environmentId));
  }

  @PostMapping("/batches/{id}/approve")
  public ApiResponse<RedeemCodeBatch> approve(@PathVariable long id, Authentication auth) {
    requireBatch(auth, "redeem:approve", id);
    mfa.requireRecent();
    return ApiResponse.ok(service.approve(id, auth.getName()));
  }

  @PostMapping("/batches/{id}/reject")
  public ApiResponse<RedeemCodeBatch> reject(@PathVariable long id,
      @RequestBody(required = false) Map<String, Object> body, Authentication auth) {
    requireBatch(auth, "redeem:approve", id);
    return ApiResponse.ok(service.reject(id, text(body, "reason"), auth.getName()));
  }

  @GetMapping("/batches/{id}/stats")
  public ApiResponse<Map<String, Object>> stats(@PathVariable long id, Authentication auth) {
    requireBatch(auth, "redeem:manage", id);
    return ApiResponse.ok(service.stats(id));
  }

  @GetMapping("/batches/{id}/export")
  public ResponseEntity<String> export(@PathVariable long id, Authentication auth) {
    requireBatch(auth, "redeem:manage", id);
    return ResponseEntity.ok().header("Content-Disposition", "attachment; filename=redeem-codes-" + id + ".csv")
        .header("Cache-Control", "no-store")
        .header("Content-Type", "text/csv; charset=UTF-8").body(exports.csv(service.codesForBatch(id)));
  }

  @PostMapping("/batches/{id}/invalidate")
  public ApiResponse<RedeemCodeBatch> invalidate(@PathVariable long id,
      @RequestBody(required = false) Map<String, Object> body, Authentication auth) {
    requireBatch(auth, "redeem:manage", id);
    return ApiResponse.ok(service.invalidate(id, text(body, "reason"), auth.getName()));
  }

  @PostMapping("/batches/{id}/extend")
  public ApiResponse<RedeemCodeBatch> extend(@PathVariable long id, @RequestBody Map<String, Object> body,
      Authentication auth) {
    requireBatch(auth, "redeem:manage", id);
    return ApiResponse.ok(service.extend(id, Instant.parse(text(body, "expiresAt")), auth.getName()));
  }

  private Long issuance(Authentication auth, Map<String, Object> body) {
    authorization.require(auth, "redeem:manage");
    Object scoped = body.get("scopeToEnvironment");
    if (scoped != null && !(scoped instanceof Boolean)) throw new IllegalArgumentException("scopeToEnvironment must be a boolean");
    return scope.issuanceEnvironment(auth, Boolean.TRUE.equals(scoped));
  }

  private void requireBatch(Authentication auth, String permission, long id) {
    authorization.require(auth, permission);
    scope.require(auth, permission, service.get(id));
  }

  private Map<String, Object> metadata(Map<String, Object> body) {
    return body.get("metadata") instanceof Map<?, ?> values
        ? mapper.convertValue(values, new TypeReference<Map<String, Object>>() {}) : Map.of();
  }

  private static String text(Map<String, Object> body, String key) {
    return body == null ? "" : Objects.toString(body.get(key), "");
  }
}
