package com.gmweb.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.gmweb.model.CommandDefinition;
import com.gmweb.model.OperationTask;
import com.gmweb.repo.*;
import com.gmweb.security.AuthorizationService;
import com.gmweb.security.TenantContext;
import com.gmweb.web.OperationConflictException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.util.*;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * Declarative command engine (roadmap 4.4 / CMD-001, CMD-002).
 *
 * <p>A command definition declares its input schema, target spec, preview, executor, compensator,
 * risk level and permission. Execution creates a durable task that moves through {@code
 * DRAFT/PREVIEWED/PENDING_APPROVAL/QUEUED/RUNNING/SUCCEEDED/PARTIAL_FAILED/FAILED/CANCELLED}, with
 * preview, second confirmation, idempotency, approval, asynchronous execution, retry, cancel and
 * manual review for uncertain remote results.
 */
@Service
public class CommandEngineService {
  public static final Set<String> TERMINAL =
      Set.of("SUCCEEDED", "PARTIAL_FAILED", "FAILED", "CANCELLED");
  public static final Set<String> MANUAL_REVIEW = Set.of("MANUAL_REVIEW");

  private final CommandDefinitionRepository definitions;
  private final OperationTaskRepository tasks;
  private final CommandTaskTransitions transitions;
  private final CommandTaskAccess taskAccess;
  private final CommandTaskAttachments attachments;
  private final WorkflowCommandGate workflowGate;
  private final IdempotencyRecordRepository idempotency;
  private final OperationPreviewService previewService;
  private final OperationExecutorRegistry executors;
  private final ConnectorEndpointResolver endpoints;
  private final SchemaValidationService schemaValidation;
  private final AuthorizationService authorization;
  private final AuditService audit;
  private final MetricsService metrics;
  private final ObjectMapper mapper;

  public CommandEngineService(
      CommandDefinitionRepository definitions,
      OperationTaskRepository tasks,
      CommandTaskTransitions transitions,
      CommandTaskAccess taskAccess,
      CommandTaskAttachments attachments,
      WorkflowCommandGate workflowGate,
      IdempotencyRecordRepository idempotency,
      OperationPreviewService previewService,
      OperationExecutorRegistry executors,
      ConnectorEndpointResolver endpoints,
      SchemaValidationService schemaValidation,
      AuthorizationService authorization,
      AuditService audit,
      MetricsService metrics,
      ObjectMapper mapper) {
    this.definitions = definitions;
    this.tasks = tasks;
    this.transitions = transitions;
    this.taskAccess = taskAccess;
    this.attachments = attachments;
    this.workflowGate = workflowGate;
    this.idempotency = idempotency;
    this.previewService = previewService;
    this.executors = executors;
    this.endpoints = endpoints;
    this.schemaValidation = schemaValidation;
    this.authorization = authorization;
    this.audit = audit;
    this.metrics = metrics;
    this.mapper = mapper;
  }

  private long tenant() {
    return TenantContext.require();
  }

  // ------------------------------------------------------------------ definitions

  public List<CommandDefinition> definitions() {
    return definitions.findByTenantIdOrderByCommandKeyAsc(tenant());
  }

  public CommandDefinition definition(String key) {
    return definitions
        .findByTenantIdAndCommandKey(tenant(), key)
        .orElseThrow(() -> new IllegalArgumentException("Command definition not found"));
  }

  @Transactional
  public CommandDefinition saveDefinition(Map<String, Object> body, String actor) {
    String key = Objects.toString(body.get("commandKey"), null);
    if (key == null || !key.matches("[a-z0-9][a-z0-9._-]{0,159}"))
      throw new IllegalArgumentException("commandKey is invalid");
    String inputSchema = write(body.getOrDefault("inputSchema", Map.of("type", "object")));
    var validation = schemaValidation.validateSchema(inputSchema);
    if (!validation.valid())
      throw new IllegalArgumentException("Invalid input schema: " + validation.errors());
    CommandTaskAttachments.validateSchema(read(inputSchema));
    String risk =
        Objects.toString(body.getOrDefault("riskLevel", "LOW"), "LOW").toUpperCase(Locale.ROOT);
    if (!Set.of("LOW", "MEDIUM", "HIGH", "CRITICAL").contains(risk))
      throw new IllegalArgumentException("Unsupported risk level");
    String executorKind =
        Objects.toString(body.getOrDefault("executorKind", "REMOTE"), "REMOTE")
            .toUpperCase(Locale.ROOT);
    if (!executors.supports(executorKind))
      throw new IllegalArgumentException("Unsupported executor kind: " + executorKind);
    PlayerModerationTarget playerStatus = PlayerModerationTarget.forKind(executorKind);
    String executorRef = Objects.toString(body.get("executorRef"), null);
    Object targetSpec = body.get("targetSpec");
    if ("ZONE_STATUS".equals(executorKind)) {
      if (!(body.get("targetSpec") instanceof Map<?, ?> spec) || !"ZONE_STATUS".equals(spec.get("kind")))
        throw new IllegalArgumentException("区服状态命令需要 ZONE_STATUS 目标");
      risk = "HIGH";
    }
    CommandDefinition definition =
        definitions.findByTenantIdAndCommandKey(tenant(), key).orElseGet(CommandDefinition::new);
    PlayerModerationTarget priorModeration = PlayerModerationTarget.forKind(definition.getExecutorKind());
    if (ZoneLoginCommand.KIND.equals(executorKind) || ZoneLoginCommand.KIND.equals(definition.getExecutorKind())) {
      requireTenantCommandManager();
      if (!ZoneLoginCommand.KIND.equals(executorKind))
        throw new IllegalArgumentException("区服登录命令不能改用其他执行器");
      requireManagedEndpoint(executorRef, "区服登录命令");
      risk = "HIGH";
      inputSchema = write(ZoneLoginCommand.inputSchema());
      targetSpec = Map.of("kind", ZoneLoginCommand.KIND);
    }
    if (PlayerItemGrantCommand.KIND.equals(executorKind) || PlayerItemGrantCommand.KIND.equals(definition.getExecutorKind())) {
      requireTenantCommandManager();
      if (!PlayerItemGrantCommand.KIND.equals(executorKind))
        throw new IllegalArgumentException("物品发放命令不能改用其他执行器");
      requireManagedEndpoint(executorRef, "物品发放命令");
      risk = "HIGH";
      inputSchema = write(PlayerItemGrantCommand.inputSchema());
      targetSpec = Map.of("kind", PlayerItemGrantCommand.KIND);
    }
    if (playerStatus != null || priorModeration != null) {
      requireTenantCommandManager();
      if (playerStatus == null || (priorModeration != null && priorModeration != playerStatus))
        throw new IllegalArgumentException("角色状态命令不能改用其他执行器");
      requireManagedEndpoint(executorRef, "角色状态命令");
      risk = "HIGH";
      inputSchema = write(PlayerStatusCommand.inputSchema(playerStatus));
      targetSpec = Map.of("kind", playerStatus.kind);
    }
    definition.setTenantId(tenant());
    definition.setCommandKey(key);
    definition.setName(Objects.toString(body.getOrDefault("name", key), key));
    definition.setCategory(Objects.toString(body.get("category"), null));
    definition.setRiskLevel(risk);
    definition.setInputSchemaJson(inputSchema);
    definition.setTargetSpecJson(writeOrNull(targetSpec));
    definition.setPreviewSpecJson(writeOrNull(body.get("previewSpec")));
    definition.setExecutorKind(executorKind);
    definition.setExecutorRef(executorRef);
    definition.setCompensatorRef(Objects.toString(body.get("compensatorRef"), null));
    // High-risk commands always require approval and idempotency, whatever the caller asked for.
    boolean approval =
        Boolean.parseBoolean(String.valueOf(body.getOrDefault("approvalRequired", false)))
            || Set.of("HIGH", "CRITICAL").contains(risk);
    definition.setApprovalRequired(approval);
    definition.setIdempotent(
        Set.of("HIGH", "CRITICAL").contains(risk) || !Boolean.FALSE.equals(body.get("idempotent")));
    definition.setRequiresPermission(switch (executorKind) {
      case "ZONE_STATUS", ZoneLoginCommand.KIND -> "config:release";
      case PlayerStatusCommand.KIND, PlayerChatCommand.KIND, PlayerKickCommand.KIND -> "players:write";
      case PlayerItemGrantCommand.KIND -> "operations:submit";
      default -> Objects.toString(body.get("requiresPermission"), null);
    });
    definition.setStatus("PUBLISHED");
    definition.setCreatedBy(actor);
    definition.setUpdatedAt(Instant.now());
    return definitions.save(definition);
  }

  private void requireTenantCommandManager() {
    if (!authorization.hasTenantPermission(SecurityContextHolder.getContext().getAuthentication(), "command:manage"))
      throw new org.springframework.security.access.AccessDeniedException("Missing tenant command management permission");
  }

  private void requireManagedEndpoint(String executorRef, String label) {
    if (executorRef == null || !executorRef.matches("connection:[^#\\r\\n]+#/.+"))
      throw new IllegalArgumentException(label + "需要明确的远端连接和路径");
    endpoints.commandStamp(tenant(), executorRef);
  }

  /** Validates a payload against the command's input schema. */
  public Map<String, Object> validateInput(String commandKey, Map<String, Object> payload) {
    CommandDefinition definition = definition(commandKey);
    var result = schemaValidation.validatePayload(definition.getInputSchemaJson(), write(payload));
    Map<String, Object> response = new LinkedHashMap<>();
    response.put("valid", result.valid());
    response.put("errors", result.errors());
    response.put("defaults", result.defaults());
    response.put("riskLevel", definition.getRiskLevel());
    response.put("approvalRequired", definition.isApprovalRequired());
    response.put("requiresPermission", definition.getRequiresPermission());
    return response;
  }

  // ---------------------------------------------------------------------- preview

  /** Preview returns target count, samples, risk and estimated cost without side effects. */
  public Map<String, Object> preview(String commandKey, Map<String, Object> payload) {
    return preview(commandKey, payload, null);
  }

  public Map<String, Object> preview(String commandKey, Map<String, Object> payload, Long version) {
    CommandDefinition definition = definition(commandKey);
    requirePermission(definition);
    requireVersion(definition, version);
    if (zoneCommand(definition) && version == null)
      throw new IllegalArgumentException("区服状态命令需要显式指定版本");
    if (gameRoleCommand(definition) && version == null)
      throw new IllegalArgumentException("角色命令需要显式指定版本");
    if (version != null) {
      var validation = schemaValidation.validatePayload(definition.getInputSchemaJson(), write(payload));
      if (!validation.valid()) throw new IllegalArgumentException("命令参数无效 " + validation.errors());
    }
    attachments.checkPreview(read(definition.getInputSchemaJson()), payload);
    Map<String, Object> result = previewService.preview(definition, payload);
    if (Boolean.TRUE.equals(result.get("valid"))) {
      if (zoneCommand(definition)) {
        OperationTask target = new OperationTask();
        target.setCommandKey(commandKey);
        zoneTarget(target, result);
        requireExecutionPermission(definition, target);
      }
      if (remote(definition)) {
        String destination = endpoints.commandStamp(tenant(), definition.getExecutorRef());
        result.put("destinationStamp", previewStamp(definition, destination, hash(commandKey, payload), definition.getVersion(),
            (String) result.remove("gameReceiptStamp")));
      }
    }
    return result;
  }

  // ---------------------------------------------------------------------- submit

  @Transactional
  public OperationTask submit(
      String commandKey,
      Map<String, Object> payload,
      String idempotencyKey,
      boolean confirm,
      String actor) {
    return submit(commandKey, payload, idempotencyKey, confirm, actor, false);
  }

  @Transactional
  public OperationTask submit(
      String commandKey,
      Map<String, Object> payload,
      String idempotencyKey,
      boolean confirm,
      String actor,
      boolean requireApproval) {
    return submit(commandKey, payload, idempotencyKey, confirm, actor, requireApproval, null);
  }

  @Transactional
  public OperationTask submit(
      String commandKey, Map<String, Object> payload, String idempotencyKey, boolean confirm, String actor,
      boolean requireApproval, Long version) {
    return submit(commandKey, payload, idempotencyKey, confirm, actor, requireApproval, version, null);
  }

  @Transactional
  public OperationTask submit(
      String commandKey, Map<String, Object> payload, String idempotencyKey, boolean confirm, String actor,
      boolean requireApproval, Long version, String previewDestination) {
    CommandDefinition definition = submissionDefinition(commandKey, idempotencyKey, confirm);
    String hash = hash(commandKey, payload);
    var prior = replaySubmission(definition, hash, idempotencyKey, actor, version, previewDestination);
    if (prior.isPresent()) return prior.get();
    requireVersion(definition, version);
    boolean zoneScoped = zoneCommand(definition);
    if (zoneScoped && (version == null || !confirm)) throw new IllegalArgumentException("区服命令需要指定版本并确认");
    if (ZoneLoginCommand.KIND.equals(definition.getExecutorKind()) && previewDestination == null)
      throw new IllegalArgumentException("请先预览区服登录变更");
    if (gameRoleCommand(definition) && (version == null || previewDestination == null))
      throw new IllegalArgumentException("请先预览角色操作");
    Map<String, Object> preview = previewService.preview(definition, payload);
    if (!Boolean.TRUE.equals(preview.get("valid")))
      throw new IllegalArgumentException("Preview validation failed: " + preview.get("errors"));
    var validation =
        schemaValidation.validatePayload(definition.getInputSchemaJson(), write(payload));
    if (!validation.valid())
      throw new IllegalArgumentException("Invalid command input: " + validation.errors());
    String destination = null;
    String receiptStamp = (String) preview.get("gameReceiptStamp");
    if (remote(definition)) {
      destination = endpoints.commandStamp(tenant(), definition.getExecutorRef());
      if (previewDestination != null && !previewDestination.equals(
          previewStamp(definition, destination, hash, definition.getVersion(), receiptStamp)))
        throw new OperationConflictException("命令参数或远端连接配置已变更，请重新预览");
    }
    OperationTask task = new OperationTask();
    task.setTenantId(tenant());
    task.setCommandKey(commandKey);
    task.setGameId(TenantContext.gameId());
    task.setEnvironmentId(TenantContext.environmentId());
    task.setZoneId(TenantContext.zoneId());
    if (zoneScoped) zoneTarget(task, preview);
    if (task.getGameId() != null || task.getEnvironmentId() != null || task.getZoneId() != null)
      requireExecutionPermission(definition, task);
    task.setOperationKind(commandKey);
    task.setExecutorKind(definition.getExecutorKind());
    task.setCommandVersion(destination == null ? version : Long.valueOf(definition.getVersion()));
    task.setCommandDestinationStamp(destination);
    if (PlayerItemGrantCommand.KIND.equals(definition.getExecutorKind())) task.setItemGrantReceiptStamp(receiptStamp);
    else task.setPlayerStatusReceiptStamp(receiptStamp);
    task.setIdempotencyKey(idempotencyKey);
    task.setIdempotencyScope(idempotencyKey);
    task.setOperatorName(actor);
    task.setRequestPayload(write(payload));
    task.setCommandReviewSummary(reviewSummary(definition, payload));
    int targetCount = (int) Math.min(Integer.MAX_VALUE, number(preview.get("targetCount")));
    task.setTargetCount(targetCount);
    task.setTotalItems(targetCount);
    task.setOperationId("cmd-" + UUID.randomUUID());
    task.setStatus(
        (requireApproval || definition.isApprovalRequired()) ? "PENDING_APPROVAL" : "QUEUED");
    OperationTask saved = insertSubmittedTask(task);
    attachments.link(saved, read(definition.getInputSchemaJson()), payload);
    recordIdempotency(commandKey, payload, idempotencyKey, saved);
    if (saved.getStatus().equals("QUEUED"))
      audit.record(actor, "COMMAND_QUEUED", commandKey, "taskId=" + saved.getId());
    else
      audit.record(
          actor,
          "COMMAND_ACCEPTED",
          commandKey,
          "taskId=" + saved.getId() + ",status=" + saved.getStatus());
    return saved;
  }

  @Transactional(readOnly = true, propagation = Propagation.REQUIRES_NEW)
  Optional<OperationTask> replaySubmission(
      String commandKey, Map<String, Object> payload, String key, boolean confirm, String actor,
      Long version, String previewDestination) {
    return replaySubmission(submissionDefinition(commandKey, key, confirm), hash(commandKey, payload),
        key, actor, version, previewDestination);
  }

  private CommandDefinition submissionDefinition(String commandKey, String key, boolean confirm) {
    CommandDefinition definition = definition(commandKey);
    if (!"PUBLISHED".equals(definition.getStatus()))
      throw new IllegalStateException("Command definition is not published");
    requirePermission(definition);
    if (definition.isIdempotent() && (key == null || key.isBlank()))
      throw new IllegalArgumentException("Idempotency-Key is required for this command");
    boolean highRisk = Set.of("HIGH", "CRITICAL").contains(definition.getRiskLevel());
    if ((highRisk || definition.isApprovalRequired()) && !confirm)
      throw new IllegalArgumentException("This command requires an explicit confirmation");
    return definition;
  }

  private Optional<OperationTask> replaySubmission(
      CommandDefinition definition, String hash, String key, String actor, Long version, String previewDestination) {
    if (key == null || key.isBlank()) return Optional.empty();
    return idempotency.findByTenantIdAndIdempotencyKey(tenant(), scopedIdempotencyKey(key)).map(record -> {
      if (!record.getOperationKind().equals(definition.getCommandKey()) || !record.getRequestHash().equals(hash))
        throw new OperationConflictException("Idempotency-Key was already used for a different request");
      OperationTask accepted = findByOperatorReference(record.getOperationId());
      if (!actor.equals(accepted.getOperatorName()))
        throw new OperationConflictException("该幂等键已由其他申请使用");
      if ((version != null && !Objects.equals(version, accepted.getCommandVersion()))
          || (previewDestination != null && !previewDestination.equals(
              previewStamp(definition, accepted.getCommandDestinationStamp(), hash, accepted.getCommandVersion(),
                  CommandTaskTransitions.gameReceiptStamp(accepted)))))
        throw new OperationConflictException("该幂等键已用于其他命令版本");
      if (accepted.getGameId() != null || accepted.getEnvironmentId() != null || accepted.getZoneId() != null)
        requireExecutionPermission(definition, accepted);
      return accepted;
    });
  }

  private OperationTask insertSubmittedTask(OperationTask task) {
    try {
      return tasks.saveAndFlush(task);
    } catch (DataIntegrityViolationException failure) {
      if (task.getIdempotencyKey() == null || task.getIdempotencyKey().isBlank()) throw failure;
      throw new SubmissionInsertConflict(failure);
    }
  }

  static final class SubmissionInsertConflict extends DataIntegrityViolationException {
    final DataIntegrityViolationException original;

    SubmissionInsertConflict(DataIntegrityViolationException original) {
      super(original.getMessage(), original);
      this.original = original;
    }
  }

  /** Approves a pending command; execution is queued, never run inside the approval request. */
  @Transactional
  public OperationTask approve(long id, boolean approve, String reason, String actor) {
    OperationTask task = transitions.lock(id);
    taskAccess.require(task, "command:approve");
    if (!"PENDING_APPROVAL".equals(task.getStatus())) return task;
    if (actor.equals(task.getOperatorName()))
      throw new IllegalArgumentException("The submitter cannot approve their own command");
    if (approve) {
      workflowGate.requireActive(task);
      task.setStatus("QUEUED");
      task.setResultMessage("approved");
      task.setReviewReason(trim(reason, 500));
      audit.record(actor, "COMMAND_APPROVED", task.getCommandKey(), "taskId=" + id);
    } else {
      task.setStatus("CANCELLED");
      task.setReviewReason(trim(reason, 500));
      audit.record(actor, "COMMAND_REJECTED", task.getCommandKey(), "taskId=" + id);
    }
    task.setUpdatedAt(Instant.now());
    return tasks.save(task);
  }

  @Transactional
  public OperationTask cancel(long id, String reason, String actor) {
    return cancel(id, reason, actor, true);
  }

  @Transactional
  public OperationTask cancelScheduled(long id, String reason, String actor) {
    return cancel(id, reason, actor, false);
  }

  private OperationTask cancel(long id, String reason, String actor, boolean interactive) {
    OperationTask task = transitions.lock(id);
    if (interactive) {
      taskAccess.require(task, "command:submit");
      if (!actor.equals(task.getOperatorName())) throw new org.springframework.security.access.AccessDeniedException("Only the submitter can withdraw the command");
    }
    if (TERMINAL.contains(task.getStatus())) return task;
    if (OperationTask.RUNNING.equals(task.getStatus()) || OperationTask.MANUAL_REVIEW.equals(task.getStatus()))
      throw new OperationConflictException("命令已开始执行，请核对远端结果");
    task.setStatus("CANCELLED");
    task.setReviewReason(trim(reason, 500));
    task.setUpdatedAt(Instant.now());
    audit.record(actor, "COMMAND_CANCELLED", task.getCommandKey(), "taskId=" + id);
    return tasks.save(task);
  }

  @Transactional
  public OperationTask retry(long id, String actor) {
    OperationTask task = transitions.lock(id);
    taskAccess.require(task, "command:submit");
    if (ZoneLoginCommand.KIND.equals(task.getExecutorKind()))
      throw new IllegalArgumentException("区服登录命令需要重新探测并申请审批");
    if (PlayerItemGrantCommand.KIND.equals(task.getExecutorKind()))
      throw new IllegalArgumentException("物品发放命令需要重新选择目标并申请审批");
    if (!Set.of("FAILED", "PARTIAL_FAILED").contains(task.getStatus()))
      throw new IllegalArgumentException("Only failed tasks can be retried");
    if (task.getSucceededItems() > 0)
      throw new IllegalArgumentException("命令已完成部分目标，请核对结果后为失败目标单独提交命令");
    workflowGate.requireActive(task);
    task.setStatus("QUEUED");
    task.setFailureClass(null);
    task.setNextAttemptAt(null);
    task.setUpdatedAt(Instant.now());
    audit.record(actor, "COMMAND_RETRIED", task.getCommandKey(), "taskId=" + id);
    return tasks.save(task);
  }

  @Transactional
  public OperationTask manualReview(long id, String reason, String actor) {
    OperationTask task = transitions.lock(id);
    taskAccess.require(task, "command:approve");
    if (OperationTask.MANUAL_REVIEW.equals(task.getStatus())) return task;
    if (!Set.of(OperationTask.FAILED, OperationTask.PARTIAL_FAILED).contains(task.getStatus()))
      throw new OperationConflictException("当前命令状态不能转为人工复核");
    task.setStatus("MANUAL_REVIEW");
    task.setReviewReason(trim(reason, 500));
    task.setUpdatedAt(Instant.now());
    audit.record(actor, "COMMAND_MANUAL_REVIEW", task.getCommandKey(), "taskId=" + id);
    return tasks.save(task);
  }

  // -------------------------------------------------------------------- execution

  /**
   * Executes one queued task. Called by the worker under a lease; a remote timeout is classified as
   * UNKNOWN so it lands in manual review instead of being retried blindly and double-applying a
   * reward.
   */
  public OperationTask execute(long id, String worker) {
    OperationTask task = get(id);
    if (!OperationTask.RUNNING.equals(task.getStatus()) || !worker.equals(task.getWorkerId())
        || task.getLeaseUntil() == null || !task.getLeaseUntil().isAfter(Instant.now()))
      return task;
    long started = System.nanoTime();
    try {
      workflowGate.requireActive(task);
    } catch (OperationConflictException expired) {
      return recordOutcome(transitions.fail(task, "PERMANENT", expired.getMessage()), started);
    }
    CommandDefinition definition;
    try {
      definition = definition(task.getCommandKey());
    } catch (RuntimeException e) {
      return recordOutcome(transitions.fail(task, "PERMANENT", "Command definition is unavailable"), started);
    }
    OperationExecutor.ExecutionResult result;
    try {
      requireExecutionPermission(definition, task);
      if (!"PUBLISHED".equals(definition.getStatus()))
        throw new IllegalArgumentException("Command definition is no longer published");
      if (task.getCommandVersion() != null && task.getCommandVersion() != definition.getVersion())
        throw new IllegalArgumentException("命令定义版本已变更，请重新预览并提交");
      if (remote(definition) && task.getCommandDestinationStamp() == null)
        throw new IllegalArgumentException("命令缺少远端连接版本，请重新预览并提交");
      Map<String, Object> payload = read(task.getRequestPayload());
      var validation =
          schemaValidation.validatePayload(
              definition.getInputSchemaJson(), task.getRequestPayload());
      if (!validation.valid())
        throw new IllegalArgumentException(
            "Input no longer satisfies the command schema: "
                + String.join("; ", validation.errors()));
      OperationExecutor executor = executors.require(definition.getExecutorKind());
      result = executor.execute(definition, payload, task);
    } catch (RemoteOutcomeUnknownException e) {
      return recordOutcome(transitions.fail(task, "UNKNOWN", e.getMessage()), started);
    } catch (RemoteRetryableException e) {
      return recordOutcome(transitions.fail(task, "RETRYABLE", e.getMessage()), started);
    } catch (IllegalArgumentException | org.springframework.security.access.AccessDeniedException e) {
      String message = e instanceof org.springframework.security.access.AccessDeniedException
          ? "提交人已失去命令执行权限" : e.getMessage();
      return recordOutcome(transitions.fail(task, "PERMANENT", message), started);
    } catch (RuntimeException e) {
      return recordOutcome(transitions.fail(task, "UNKNOWN", "命令结果未知，请核对远端事实"), started);
    }
    return recordOutcome(transitions.settleExecution(task, result), started);
  }

  private OperationTask recordOutcome(CommandTaskTransitions.Settlement settlement, long started) {
    OperationTask task = settlement.task();
    Duration elapsed = Duration.ofNanos(System.nanoTime() - started);
    if (settlement.applied()) metrics.recordCommand(OperationTask.SUCCEEDED.equals(task.getStatus()), elapsed);
    else metrics.recordDiscardedCommandOutcome(elapsed);
    return task;
  }

  public List<OperationTask> list(String status, String operationId) {
    if (operationId != null) {
      if (operationId.isBlank() || operationId.length() > 200)
        throw new IllegalArgumentException("请输入有效的操作 ID");
      return tasks.findByTenantIdAndOperationIdAndCommandKeyIsNotNullOrderByIdDesc(tenant(), operationId).stream()
          // MySQL may match case or accent equivalents under the existing column collation.
          .filter(task -> operationId.equals(task.getOperationId()))
          .filter(task -> status == null || status.isBlank() || status.equals(task.getStatus()))
          .toList();
    }
    return status == null || status.isBlank()
        ? tasks.findByTenantIdAndCommandKeyIsNotNullOrderByCreatedAtDesc(tenant())
        : tasks.findByTenantIdAndStatusAndCommandKeyIsNotNullOrderByCreatedAtDesc(tenant(), status);
  }

  public OperationTask readTask(long id) {
    return taskAccess.require(get(id), "command:read");
  }

  private static void zoneTarget(OperationTask task, Map<String, Object> preview) {
    Map<?, ?> target = (Map<?, ?>) ((List<?>) preview.get("samples")).get(0);
    task.setZoneId((Long) target.get("id"));
    task.setGameId((Long) target.get("gameId"));
    task.setEnvironmentId((Long) target.get("environmentId"));
  }

  private void requireExecutionPermission(CommandDefinition definition, OperationTask task) {
    taskAccess.require(task, "command:submit");
    if (definition.getRequiresPermission() != null && !definition.getRequiresPermission().isBlank())
      taskAccess.require(task, definition.getRequiresPermission());
    if (ZoneLoginCommand.KIND.equals(definition.getExecutorKind()))
      taskAccess.require(task, "datasource:execute");
  }

  public OperationTask get(long id) {
    return tasks
        .findByTenantIdAndId(tenant(), id)
        .filter(task -> task.getCommandKey() != null)
        .orElseThrow(() -> new IllegalArgumentException("Command task not found"));
  }

  private void recordIdempotency(
      String commandKey, Map<String, Object> payload, String key, OperationTask task) {
    if (key == null || key.isBlank()) return;
    String scopedKey = scopedIdempotencyKey(key);
    com.gmweb.model.IdempotencyRecord record = new com.gmweb.model.IdempotencyRecord();
    record.setTenantId(tenant());
    record.setIdempotencyKey(scopedKey);
    record.setOperationKind(commandKey);
    record.setRequestHash(hash(commandKey, payload));
    record.setOperationId(task.getOperationId());
    record.setStatus(task.getStatus());
    record.setTargetCount(task.getTargetCount());
    record.setResultMessage(task.getResultMessage());
    idempotency.save(record);
  }

  private String scopedIdempotencyKey(String key) {
    return tenant() + ":" + key;
  }

  /**
   * Scheduler recovery probe (R4 P1): resolves the accepted COMMAND child for a run idempotency
   * key through the durable idempotency record, without accepting any new operation.
   */
  public java.util.Optional<OperationTask> findAcceptedByIdempotencyKey(String key) {
    if (key == null || key.isBlank()) return java.util.Optional.empty();
    return idempotency
        .findByTenantIdAndIdempotencyKey(tenant(), scopedIdempotencyKey(key))
        .map(com.gmweb.model.IdempotencyRecord::getOperationId)
        .flatMap(operationId -> tasks.findByTenantIdAndOperationId(tenant(), operationId));
  }

  private OperationTask findByOperatorReference(String operationId) {
    if (operationId == null)
      throw new IllegalArgumentException("Idempotent request has no task reference");
    return tasks
        .findByTenantIdAndOperationId(tenant(), operationId)
        .orElseThrow(
            () ->
                new IllegalArgumentException(
                    "Idempotent request refers to a task that is no longer available"));
  }

  private void requirePermission(CommandDefinition definition) {
    if (definition.getRequiresPermission() == null || definition.getRequiresPermission().isBlank())
      return;
    if (!authorization.has(
        SecurityContextHolder.getContext().getAuthentication(), definition.getRequiresPermission()))
      throw new org.springframework.security.access.AccessDeniedException(
          "Missing permission: " + definition.getRequiresPermission());
  }

  private void requireVersion(CommandDefinition definition, Long version) {
    if (version != null && (!"PUBLISHED".equals(definition.getStatus()) || version != definition.getVersion()))
      throw new OperationConflictException("命令定义版本已变更，请重新配置页面");
  }

  private String reviewSummary(CommandDefinition definition, Map<String, Object> payload) {
    Map<String, Object> summary = new LinkedHashMap<>();
    if ("ZONE_STATUS".equals(definition.getExecutorKind())) {
      summary.put("status", payload.get("status"));
      summary.put("reason", payload.get("reason"));
    } else if (ZoneLoginCommand.KIND.equals(definition.getExecutorKind())) {
      for (String field : List.of("expectedLoginOpen", "loginOpen", "reason"))
        summary.put(field, payload.get(field));
    } else if (PlayerItemGrantCommand.KIND.equals(definition.getExecutorKind())) {
      for (String field : List.of("characterId", "itemId", "quantity", "reason"))
        summary.put(field, payload.get(field));
    } else if (PlayerModerationTarget.forKind(definition.getExecutorKind()) != null) {
      for (String field : List.of("characterId", "expectedState", "status", "reason"))
        summary.put(field, payload.get(field));
    } else {
      for (String key : schemaValidation.reviewableScalars(definition.getInputSchemaJson())) {
        Object value = payload.get(key);
        if (value instanceof Boolean || value instanceof Number || (value instanceof String text && text.length() <= 500))
          summary.put(key, value);
        if (summary.size() == 12) break;
      }
    }
    return summary.isEmpty() ? null : write(summary);
  }

  private boolean remote(CommandDefinition definition) {
    return "REMOTE".equals(definition.getExecutorKind()) || zoneCommand(definition)
        || gameRoleCommand(definition);
  }

  private static boolean gameRoleCommand(CommandDefinition definition) {
    return PlayerModerationTarget.forKind(definition.getExecutorKind()) != null
        || PlayerItemGrantCommand.KIND.equals(definition.getExecutorKind());
  }

  private static boolean zoneCommand(CommandDefinition definition) {
    return "ZONE_STATUS".equals(definition.getExecutorKind()) || ZoneLoginCommand.KIND.equals(definition.getExecutorKind());
  }

  private static String previewStamp(CommandDefinition definition, String destination, String payloadHash, Long version,
      String receiptStamp) {
    if (destination == null || (!gameRoleCommand(definition)
        && !ZoneLoginCommand.KIND.equals(definition.getExecutorKind()))) return destination;
    try {
      String input = destination + "|" + payloadHash + "|" + version;
      if (receiptStamp != null) input += "|" + receiptStamp;
      return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(input.getBytes(StandardCharsets.UTF_8)));
    } catch (java.security.NoSuchAlgorithmException impossible) {
      throw new IllegalStateException(impossible);
    }
  }

  private long number(Object value) {
    if (value instanceof Number number) return number.longValue();
    return 0L;
  }

  private String trim(String value, int max) {
    if (value == null) return null;
    return value.length() > max ? value.substring(0, max) : value;
  }

  private String hash(String commandKey, Map<String, Object> payload) {
    try {
      byte[] digest =
          MessageDigest.getInstance("SHA-256")
              .digest(
                  (commandKey
                          + "\n"
                          + TenantContext.gameId()
                          + ":"
                          + TenantContext.environmentId()
                          + (TenantContext.zoneId() == null ? "" : ":" + TenantContext.zoneId())
                          + "\n"
                          + mapper
                              .writer()
                              .with(
                                  com.fasterxml.jackson.databind.SerializationFeature
                                      .ORDER_MAP_ENTRIES_BY_KEYS)
                              .writeValueAsString(payload))
                      .getBytes(StandardCharsets.UTF_8));
      StringBuilder builder = new StringBuilder();
      for (byte b : digest) builder.append(String.format("%02x", b));
      return builder.toString();
    } catch (Exception e) {
      throw new IllegalStateException(e);
    }
  }

  private String write(Object value) {
    try {
      return mapper.writeValueAsString(value == null ? Map.of() : value);
    } catch (Exception e) {
      throw new IllegalArgumentException("Payload is not serializable");
    }
  }

  private String writeOrNull(Object value) {
    return value == null ? null : write(value);
  }

  @SuppressWarnings("unchecked")
  private Map<String, Object> read(String json) {
    try {
      return mapper.readValue(json == null ? "{}" : json, Map.class);
    } catch (Exception e) {
      throw new IllegalArgumentException("Stored payload is invalid");
    }
  }
}
