package com.gmweb.web;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.gmweb.model.CommandDefinition;
import com.gmweb.model.OperationTask;
import com.gmweb.security.AuthorizationService;
import com.gmweb.security.MfaStepUpPolicy;
import com.gmweb.service.CommandEngineService;
import com.gmweb.service.CommandSubmission;
import com.gmweb.service.CommandTaskAccess;
import com.gmweb.service.PlayerStatusReconciliation;
import java.security.Principal;
import java.util.*;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.bind.annotation.*;

/** Declarative command API (roadmap 4.4 / CMD-001, CMD-002). */
@RestController
@RequestMapping("/api/commands")
public class CommandController {
  private final CommandEngineService commands;
  private final CommandSubmission submissions;
  private final AuthorizationService authorization;
  private final CommandTaskAccess taskAccess;
  private final ObjectMapper mapper;
  private final PlayerStatusReconciliation reconciliation;
  private final MfaStepUpPolicy mfa;

  public CommandController(CommandEngineService commands, CommandSubmission submissions, AuthorizationService authorization,
      CommandTaskAccess taskAccess, ObjectMapper mapper, PlayerStatusReconciliation reconciliation, MfaStepUpPolicy mfa) {
    this.commands = commands;
    this.submissions = submissions;
    this.authorization = authorization;
    this.taskAccess = taskAccess;
    this.mapper = mapper;
    this.reconciliation = reconciliation;
    this.mfa = mfa;
  }

  private CommandTaskView view(OperationTask task) {
    return CommandTaskView.of(task, mapper);
  }

  private void require(String permission) {
    authorization.require(SecurityContextHolder.getContext().getAuthentication(), permission);
  }

  private String actor(Principal principal) {
    return principal == null ? "system" : principal.getName();
  }

  @GetMapping("/definitions")
  public ApiResponse<List<CommandDefinition>> definitions() {
    require("command:read");
    return ApiResponse.ok(commands.definitions());
  }

  @PostMapping("/definitions")
  public ApiResponse<CommandDefinition> saveDefinition(
      @RequestBody Map<String, Object> body, Principal principal) {
    require("command:manage");
    return ApiResponse.ok(commands.saveDefinition(body, actor(principal)));
  }

  @PostMapping("/{commandKey}/validate")
  public ApiResponse<Map<String, Object>> validate(
      @PathVariable String commandKey, @RequestBody(required = false) Map<String, Object> body) {
    require("command:read");
    return ApiResponse.ok(commands.validateInput(commandKey, body == null ? Map.of() : body));
  }

  @PostMapping("/{commandKey}/preview")
  public ApiResponse<Map<String, Object>> preview(
      @PathVariable String commandKey, @RequestBody(required = false) Map<String, Object> body,
      @RequestParam(required = false) Long version) {
    require("command:read");
    return ApiResponse.ok(commands.preview(commandKey, body == null ? Map.of() : body, version));
  }

  /** Submission is asynchronous: the response carries the taskId to poll. */
  @PostMapping("/{commandKey}")
  public ResponseEntity<ApiResponse<CommandTaskView>> submit(
      @PathVariable String commandKey,
      @RequestBody(required = false) Map<String, Object> body,
      @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
      @RequestHeader(value = "X-Command-Destination", required = false) String previewDestination,
      @RequestParam(defaultValue = "true") boolean confirm,
      @RequestParam(required = false) Long version,
      Principal principal) {
    require("command:submit");
    Map<String, Object> payload = body == null ? Map.of() : body;
    OperationTask task =
        submissions.submit(commandKey, payload, idempotencyKey, confirm, actor(principal), version, previewDestination);
    return ResponseEntity.status(HttpStatus.ACCEPTED).body(ApiResponse.ok(view(task)));
  }

  @GetMapping
  public ApiResponse<List<CommandTaskView>> list(@RequestParam(required = false) String status,
      @RequestParam(required = false) String operationId) {
    require("command:read");
    return ApiResponse.ok(commands.list(status, operationId).stream().filter(task -> taskAccess.covers(task, "command:read"))
        .map(this::view).toList());
  }

  @GetMapping("/{id}")
  public ApiResponse<CommandTaskView> get(@PathVariable long id) {
    require("command:read");
    return ApiResponse.ok(view(commands.readTask(id)));
  }

  @PostMapping("/{id}/approve")
  public ApiResponse<CommandTaskView> approve(
      @PathVariable long id,
      @RequestBody(required = false) Map<String, Object> body,
      Principal principal) {
    require("command:approve");
    mfa.requireRecent();
    String reason = body == null ? null : Objects.toString(body.get("reason"), null);
    return ApiResponse.ok(view(commands.approve(id, true, reason, actor(principal))));
  }

  @PostMapping("/{id}/reject")
  public ApiResponse<CommandTaskView> reject(
      @PathVariable long id,
      @RequestBody(required = false) Map<String, Object> body,
      Principal principal) {
    require("command:approve");
    String reason = body == null ? null : Objects.toString(body.get("reason"), null);
    return ApiResponse.ok(view(commands.approve(id, false, reason, actor(principal))));
  }

  @PostMapping("/{id}/cancel")
  public ApiResponse<CommandTaskView> cancel(
      @PathVariable long id,
      @RequestBody(required = false) Map<String, Object> body,
      Principal principal) {
    require("command:submit");
    String reason = body == null ? null : Objects.toString(body.get("reason"), null);
    return ApiResponse.ok(view(commands.cancel(id, reason, actor(principal))));
  }

  @PostMapping("/{id}/retry")
  public ApiResponse<CommandTaskView> retry(@PathVariable long id, Principal principal) {
    require("command:submit");
    return ApiResponse.ok(view(commands.retry(id, actor(principal))));
  }

  @PostMapping("/{id}/manual-review")
  public ApiResponse<CommandTaskView> manualReview(
      @PathVariable long id,
      @RequestBody(required = false) Map<String, Object> body,
      Principal principal) {
    require("command:approve");
    String reason = body == null ? null : Objects.toString(body.get("reason"), null);
    return ApiResponse.ok(view(commands.manualReview(id, reason, actor(principal))));
  }

  @PostMapping("/{id}/reconcile-player-status")
  public ApiResponse<CommandTaskView> reconcilePlayerStatus(@PathVariable long id, Principal principal) {
    require("command:approve");
    return ApiResponse.ok(view(reconciliation.reconcile(id, actor(principal))));
  }

  @PostMapping("/{id}/reconcile-item-grant")
  public ApiResponse<CommandTaskView> reconcileItemGrant(@PathVariable long id, Principal principal) {
    require("command:approve");
    return ApiResponse.ok(view(reconciliation.reconcileItemGrant(id, actor(principal))));
  }
}
