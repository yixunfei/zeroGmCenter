package com.gmweb.web;

import com.gmweb.service.*;
import org.springframework.web.bind.annotation.*;
import java.security.Principal;
import java.util.Map;
import java.util.List;
import java.util.UUID;
import com.gmweb.model.Announcement;
import com.gmweb.model.OperationTask;
import com.gmweb.model.OperationApproval;
import org.springframework.security.core.Authentication;
import org.springframework.http.ResponseEntity;

@RestController
@RequestMapping("/api/operations")
public class OperationsController {
  private final OperationsService service;
  private final RedeemCodeExportService codeExport;
  private final OperationTaskService taskService;
  private final OperationApprovalService approvalService;
  private final MailScheduler mailScheduler;
  private final AnnouncementSchedules announcementSchedules;
  private final AnnouncementReceiptReview announcementReceiptReview;
  private final AnnouncementWithdrawal announcementWithdrawal;
  private final MailRewardAttachments mailRewards;
  private final com.fasterxml.jackson.databind.ObjectMapper mapper;
  private final com.gmweb.security.AuthorizationService authorization;
  public OperationsController(OperationsService service, OperationTaskService taskService, OperationApprovalService approvalService,
      MailScheduler mailScheduler, com.fasterxml.jackson.databind.ObjectMapper mapper, RedeemCodeExportService codeExport,
      com.gmweb.security.AuthorizationService authorization, AnnouncementSchedules announcementSchedules,
      AnnouncementReceiptReview announcementReceiptReview, AnnouncementWithdrawal announcementWithdrawal,
      MailRewardAttachments mailRewards) {
    this.service = service;
    this.taskService = taskService;
    this.approvalService = approvalService;
    this.mailScheduler = mailScheduler;
    this.mapper = mapper;
    this.codeExport = codeExport;
    this.authorization = authorization;
    this.announcementSchedules = announcementSchedules;
    this.announcementReceiptReview = announcementReceiptReview;
    this.announcementWithdrawal = announcementWithdrawal;
    this.mailRewards = mailRewards;
  }

  private String role(Authentication a) { return a == null ? null : a.getAuthorities().stream().map(x -> x.getAuthority().replace("ROLE_", "")).findFirst().orElse(null); }
  private String actor(Authentication a) { return a == null ? "system" : a.getName(); }

  @GetMapping("/{kind}")
  public ApiResponse<?> list(@PathVariable String kind, Authentication auth) {
    boolean includeScheduled = !"announcements".equals(kind) || canReadScheduledAnnouncements(auth);
    return ApiResponse.ok(service.list(kind, includeScheduled));
  }

  @PostMapping("/approvals")
  public ApiResponse<OperationApproval> submitApproval(@RequestBody Map<String,Object> body,
                                                         @RequestHeader("Idempotency-Key") String idem,
                                                         Authentication auth) {
    return ApiResponse.ok(approvalService.submit(body, idem, actor(auth), role(auth)));
  }

  @GetMapping("/approvals")
  public ApiResponse<List<OperationApproval>> approvals(@RequestParam(required = false) String status) {
    return ApiResponse.ok(approvalService.list(status));
  }

  @GetMapping("/approvals/{id}")
  public ApiResponse<OperationApproval> approval(@PathVariable Long id) { return ApiResponse.ok(approvalService.get(id)); }

  @PostMapping("/approvals/{id}/approve")
  public ApiResponse<OperationApproval> approve(@PathVariable Long id, @RequestBody(required = false) Map<String,Object> body, Authentication auth) {
    return ApiResponse.ok(approvalService.decide(id, true, actor(auth), role(auth), body == null ? null : String.valueOf(body.get("reason"))));
  }

  @PostMapping("/approvals/{id}/reject")
  public ApiResponse<OperationApproval> reject(@PathVariable Long id, @RequestBody(required = false) Map<String,Object> body, Authentication auth) {
    return ApiResponse.ok(approvalService.decide(id, false, actor(auth), role(auth), body == null ? null : String.valueOf(body.get("reason"))));
  }

  @PostMapping("/{kind}/preview")
  public ApiResponse<OperationPreview> preview(@PathVariable String kind, @RequestBody(required = false) Map<String, Object> body,
      Authentication auth) {
    requireCapabilityPermission(kind, body, auth);
    return ApiResponse.ok(service.preview(kind, body));
  }

  @PostMapping("/{kind}")
  public ApiResponse<OperationResult> create(@PathVariable String kind, @RequestBody Map<String, Object> body,
                                               @RequestHeader("Idempotency-Key") String idem, Authentication auth) {
    requireCapabilityPermission(kind, body, auth);
    return ApiResponse.ok(taskService.execute(kind, body, idem, actor(auth), () -> service.create(kind, body, idem, actor(auth))));
  }

  @PostMapping("/mails/{id}/cancel")
  public ApiResponse<com.gmweb.model.Mail> cancelMail(@PathVariable Long id, Authentication auth) { return ApiResponse.ok(mailScheduler.cancel(id, actor(auth))); }
  @GetMapping("/mails/reward-items")
  public ApiResponse<List<GameItemOptions.GrantOption>> mailRewardOptions(@RequestParam(defaultValue = "") String q,
      Authentication actor) {
    return ApiResponse.ok(mailRewards.options(q, actor));
  }

  @PostMapping("/announcements/{operationId}/cancel")
  public ApiResponse<Announcement> cancelAnnouncement(@PathVariable UUID operationId, Authentication auth) {
    requireTenantOperationSubmit(auth);
    return ApiResponse.ok(announcementSchedules.cancel(operationId, actor(auth)));
  }

  @PostMapping("/announcements/{operationId}/reconcile")
  public ApiResponse<Announcement> reconcileAnnouncement(@PathVariable UUID operationId, Authentication auth) {
    requireTenantOperationSubmit(auth);
    return ApiResponse.ok(announcementReceiptReview.reconcile(operationId, actor(auth)));
  }

  @PostMapping("/announcements/{operationId}/withdraw")
  public ApiResponse<Announcement> withdrawAnnouncement(@PathVariable UUID operationId, Authentication auth) {
    requireTenantOperationSubmit(auth);
    return ApiResponse.ok(announcementWithdrawal.withdraw(operationId, actor(auth)));
  }

  @PostMapping("/announcements/{id}/publish")
  public ApiResponse<com.gmweb.model.Announcement> publishAnnouncement(@PathVariable Long id, Authentication auth) { return ApiResponse.ok(service.publishAnnouncement(id, actor(auth))); }

  @PostMapping("/announcements/{id}/unpublish")
  public ApiResponse<com.gmweb.model.Announcement> unpublishAnnouncement(@PathVariable Long id, Authentication auth) { return ApiResponse.ok(service.unpublishAnnouncement(id, actor(auth))); }

  @GetMapping("/redeem-codes/batches/{batchId}/export")
  public ResponseEntity<String> exportCodes(@PathVariable Long batchId, Authentication auth) { authorization.require(auth, "redeem:manage"); String csv=codeExport.csv(service.batchCodes(batchId)); return ResponseEntity.ok().header("Content-Disposition","attachment; filename=redeem-codes-"+batchId+".csv").header("Content-Type","text/csv").body(csv); }

  @GetMapping("/redeem-codes/batches/{batchId}/stats")
  public ApiResponse<Map<String,Object>> redeemStats(@PathVariable Long batchId) { return ApiResponse.ok(service.batchStats(batchId)); }


  @PostMapping("/data-mutations")
  public ApiResponse<OperationResult> mutate(@RequestBody Map<String, Object> body,
                                               @RequestHeader("Idempotency-Key") String idem, Principal p) {
    return ApiResponse.ok(taskService.execute("data-mutations", body, idem, p == null ? "system" : p.getName(), () -> service.mutate(body, idem, p == null ? "system" : p.getName())));
  }

  @GetMapping("/tasks/{id}")
  public ApiResponse<OperationTask> task(@PathVariable Long id, Authentication auth) {
    return ApiResponse.ok(taskService.get(id).filter(task -> task.getCommandKey() == null)
        .filter(task -> !isAnnouncementSchedule(task) || canReadScheduledAnnouncements(auth))
        .orElseThrow(() -> new IllegalArgumentException("Task not found")));
  }

  @GetMapping("/tasks")
  public ApiResponse<List<OperationTask>> tasks(@RequestParam(required=false) String status, Authentication auth) {
    var visible = taskService.list(status).stream().filter(task -> task.getCommandKey() == null).toList();
    if (visible.stream().anyMatch(this::isAnnouncementSchedule) && !canReadScheduledAnnouncements(auth))
      visible = visible.stream().filter(task -> !isAnnouncementSchedule(task)).toList();
    return ApiResponse.ok(visible);
  }

  @PostMapping("/tasks/{id}/retry")
  public ApiResponse<OperationTask> retry(@PathVariable Long id) {
    OperationTask existing = taskService.get(id).orElseThrow(() -> new IllegalArgumentException("Task not found"));
    return ApiResponse.ok(taskService.retry(id, () -> {
      try {
        Map<String,Object> body = mapper.readValue(existing.getRequestPayload(), Map.class);
        String operator = existing.getOperatorName() == null ? "system" : existing.getOperatorName();
        return "data-mutations".equals(existing.getOperationKind())
            ? service.mutate(body, existing.getIdempotencyKey(), operator)
            : service.create(existing.getOperationKind(), body, existing.getIdempotencyKey(), operator);
      } catch (Exception e) { throw new IllegalArgumentException("Unable to retry task: " + e.getMessage(), e); }
    }));
  }

  private void requireCapabilityPermission(String kind, Map<String, Object> body, Authentication auth) {
    if (body != null && (("announcements".equals(kind) && body.containsKey("schedule"))
        || ("mails".equals(kind) && body.containsKey(MailRewardAttachments.FIELD)))) requireTenantOperationSubmit(auth);
  }

  private void requireTenantOperationSubmit(Authentication auth) {
    if (!authorization.hasTenantPermission(auth, "operations:submit"))
      throw new org.springframework.security.access.AccessDeniedException("需要租户范围的运营提交权限");
  }

  private boolean canReadScheduledAnnouncements(Authentication auth) {
    return authorization.hasTenantPermission(auth, "operations:read");
  }

  private boolean isAnnouncementSchedule(OperationTask task) {
    return "announcements".equals(task.getOperationKind()) && task.getOperationId() != null
        && task.getOperationId().startsWith(AnnouncementSchedules.OPERATION_PREFIX);
  }
}
