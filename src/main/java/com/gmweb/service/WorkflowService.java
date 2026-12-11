package com.gmweb.service;

import com.fasterxml.jackson.databind.*;
import com.gmweb.model.*;
import com.gmweb.repo.*;
import com.gmweb.security.TenantContext;
import com.gmweb.web.OperationConflictException;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import java.time.Instant;
import java.util.*;

/**
 * Runtime workflow engine (roadmap 4.7).
 *
 * <p>Instances pin their `definition_version`, so republishing a definition never changes
 * the meaning of a running instance and history can be replayed. Approvals support
 * countersign thresholds, the four-eyes principle, team assignment and proxy approval, and
 * a decision only emits an execution event — the worker performs any remote side effect.
 */
@Service
public class WorkflowService {
  private static final String LIFECYCLE = "lifecycle-command";
  private static final String GRAPH = "GRAPH";
  private static final String SUPPORT_REVIEW = "support-ticket-review";
  private final WorkflowDefinitionRepository definitions;
  private final WorkflowInstanceRepository instances;
  private final WorkflowTaskRepository tasks;
  private final OutboxService outbox;
  private final ObjectMapper mapper;
  private final AuditService audit;
  private final UserRepository users;
  private final TeamRepository teams;
  private final TeamMemberRepository teamMembers;
  private final WorkflowCommandSteps workflowCommands;
  private final WorkflowApprovalEscalation escalation;

  public WorkflowService(WorkflowDefinitionRepository definitions, WorkflowInstanceRepository instances,
      WorkflowTaskRepository tasks, OutboxService outbox, ObjectMapper mapper, AuditService audit,
      UserRepository users, TeamRepository teams, TeamMemberRepository teamMembers, WorkflowCommandSteps workflowCommands,
      WorkflowApprovalEscalation escalation) {
    this.definitions = definitions;
    this.instances = instances;
    this.tasks = tasks;
    this.outbox = outbox;
    this.mapper = mapper;
    this.audit = audit;
    this.users = users;
    this.teams = teams;
    this.teamMembers = teamMembers;
    this.workflowCommands = workflowCommands;
    this.escalation = escalation;
  }

  private long tenant() {
    return TenantContext.require();
  }

  @Transactional(isolation = Isolation.READ_COMMITTED)
  public WorkflowDefinition define(String key, int version, Map<String, Object> definition, String actor) {
    if (LIFECYCLE.equals(key)) throw new IllegalArgumentException("Reserved workflow key");
    return publish(key, version, definition, actor);
  }

  private WorkflowDefinition publish(String key, int version, Map<String, Object> definition, String actor) {
    if (key == null || !key.matches("[a-z0-9][a-z0-9.-]{0,99}"))
      throw new IllegalArgumentException("workflow key is invalid");
    if (version < 1) throw new IllegalArgumentException("workflow version is invalid");
    String json = write(definition);
    if (json.length() > 16000
        || json.toLowerCase(Locale.ROOT).matches(".*(script|html|classpath|executable|javascript:).*"))
      throw new IllegalArgumentException("workflow definition is unsafe");
    JsonNode body = tree(json);
    if (body.has("runtime") && !Set.of(GRAPH, "LEGACY").contains(body.path("runtime").asText()))
      throw new IllegalArgumentException("Unsupported workflow runtime");
    deadlineSeconds(body);
    if (WorkflowGraph.requested(body)) WorkflowGraph.read(body);
    else validateNodes(body.path("nodes"));
    WorkflowDefinition existing = definitions.lockVersion(tenant(), key, version).orElse(null);
    if (existing != null && "PUBLISHED".equals(existing.getStatus())) {
      if (!tree(existing.getDefinitionJson()).equals(tree(json)))
        throw new OperationConflictException("Published workflow definitions are immutable. Use a new version");
      return existing;
    }
    WorkflowDefinition d = existing == null ? new WorkflowDefinition() : existing;
    d.setTenantId(tenant());
    d.setWorkflowKey(key);
    d.setVersion(version);
    d.setDefinitionJson(json);
    d.setStatus("PUBLISHED");
    d.setPublishedVersion(version);
    d.setDefinitionHash(sha256(json));
    WorkflowDefinition saved = definitions.save(d);
    audit.record(actor, "WORKFLOW_DEFINED", key, "version=" + version);
    return saved;
  }

  @Transactional(isolation = Isolation.READ_COMMITTED)
  public WorkflowInstance start(String key, int version, String businessType, String businessKey, String idem,
      String actor, String trace) {
    return start(key, version, businessType, businessKey, idem, actor, trace, Map.of());
  }

  @Transactional(isolation = Isolation.READ_COMMITTED)
  public WorkflowInstance start(String key, int version, String businessType, String businessKey, String idem,
      String actor, String trace, Map<String, Object> variables) {
    if (key == null || !key.matches("[a-z0-9][a-z0-9.-]{0,99}")) throw new IllegalArgumentException("workflow key is invalid");
    if (LIFECYCLE.equals(key) || LIFECYCLE.equalsIgnoreCase(businessType) || SUPPORT_REVIEW.equalsIgnoreCase(businessType)
        || (idem != null && (idem.toLowerCase(Locale.ROOT).startsWith(LIFECYCLE + ":")
            || idem.toLowerCase(Locale.ROOT).startsWith(SUPPORT_REVIEW + ":"))))
      throw new IllegalArgumentException("Reserved workflow namespace");
    return createInstance(key, version, businessType, businessKey, idem, actor, trace, variables);
  }

  private WorkflowInstance createInstance(String key, int version, String businessType, String businessKey, String idem,
      String actor, String trace, Map<String, Object> variables) {
    return createInstance(key, version, businessType, businessKey, idem, actor, trace, variables, TenantContext.snapshot());
  }

  private WorkflowInstance createInstance(String key, int version, String businessType, String businessKey, String idem,
      String actor, String trace, Map<String, Object> variables, TenantContext.Snapshot target) {
    if (idem == null || idem.isBlank() || idem.length() > 170)
      throw new IllegalArgumentException("workflow idempotency key is required and must be at most 170 characters");
    if (businessType == null || businessType.isBlank() || businessType.length() > 80
        || (businessKey != null && businessKey.length() > 180)) throw new IllegalArgumentException("Invalid workflow business reference");
    long t = tenant();
    WorkflowDefinition d = definitions.lockVersion(t, key, version)
        .orElseThrow(() -> new IllegalArgumentException("workflow definition not found"));
    if (SUPPORT_REVIEW.equals(businessType) && !reviewable(d, variables))
      throw new IllegalArgumentException("请选择当前工单可用的人工审批流程版本");
    String variablesJson = write(variables);
    if (variablesJson.length() > 4000) throw new IllegalArgumentException("Workflow inputs exceed 4000 characters");
    Long gameId = target.gameId(), environmentId = target.environmentId(), zoneId = target.zoneId();
    String requestHash = requestHash(d.getId(), businessType, businessKey, actor, variablesJson, gameId, environmentId, zoneId);
    WorkflowInstance prior = instances.lockRequest(t, idem).orElse(null);
    if (prior != null) {
      String recordedHash = prior.getRequestHash() == null ? requestHash(prior) : prior.getRequestHash();
      if (!Objects.equals(recordedHash, requestHash)) throw new OperationConflictException("Workflow key was used for different inputs");
      return prior;
    }
    if (!d.isEnabled() || !"PUBLISHED".equals(d.getStatus())) throw new OperationConflictException("Workflow version is unavailable");
    WorkflowInstance i = new WorkflowInstance();
    i.setTenantId(t);
    i.setDefinitionId(d.getId());
    i.setDefinitionVersion(d.getVersion());
    i.setDefinitionHash(sha256(d.getDefinitionJson()));
    i.setRequestHash(requestHash);
    i.setGameId(gameId);
    i.setEnvironmentId(environmentId);
    i.setZoneId(zoneId);
    i.setBusinessType(businessType);
    i.setBusinessKey(businessKey);
    i.setIdempotencyKey(idem);
    i.setActor(actor);
    i.setTraceId(trace);
    i.setVariablesJson(variablesJson);
    JsonNode definition = tree(d.getDefinitionJson());
    boolean graph = WorkflowGraph.requested(definition);
    if (graph) i.setRuntimeMode(GRAPH);
    int deadlineSeconds = deadlineSeconds(definition);
    if (deadlineSeconds > 0) i.setDeadlineAt(i.getCreatedAt().plusSeconds(deadlineSeconds));
    List<JsonNode> nodes = new ArrayList<>();
    if (graph) WorkflowGraph.read(definition).selectedPath(tree(variablesJson)).forEach(node -> nodes.add(node.config()));
    else definition.path("nodes").forEach(nodes::add);
    if (graph && nodes.stream().anyMatch(node -> "COMMAND".equals(node.path("type").asText())))
      i.setCommandRequesterId(workflowCommands.requester(i));
    WorkflowInstance saved = instances.save(i);
    List<WorkflowTask> runTasks = createTasks(saved, nodes, variablesJson, graph);
    outbox.enqueue("workflow", String.valueOf(saved.getId()), "WORKFLOW_STARTED",
        Map.of("workflowInstanceId", saved.getId(), "businessType", businessType), "workflow:" + idem, actor, trace);
    audit.record(actor, "WORKFLOW_STARTED", String.valueOf(saved.getId()), "businessType=" + businessType);
    if (graph) advanceGraph(saved, runTasks, saved.getCreatedAt());
    else {
      WorkflowTask first = pendingApproval(runTasks.stream().filter(WorkflowService::isApproval).toList());
      if (first != null) activate(saved, first, saved.getCreatedAt());
    }
    return saved;
  }

  public record ReviewOption(String key, int version) {}

  public List<ReviewOption> supportReviewOptions(Map<String, Object> variables) {
    return definitions.findByTenantIdOrderByWorkflowKeyAscVersionAsc(tenant()).stream()
        .filter(d -> d.isEnabled() && "PUBLISHED".equals(d.getStatus()) && reviewable(d, variables))
        .map(d -> new ReviewOption(d.getWorkflowKey(), d.getVersion())).toList();
  }

  /** The caller owns the authorized support ticket lock and supplies server-derived variables. */
  @Transactional
  public WorkflowInstance startSupportReview(String key, int version, String ticket, String idem, String actor,
      Map<String, Object> variables) {
    if (key == null || !key.matches("[a-z0-9][a-z0-9.-]{0,99}")) throw new IllegalArgumentException("workflow key is invalid");
    var target = new TenantContext.Snapshot(tenant(), null, null, null, TenantContext.traceId(), actor);
    return createInstance(key, version, SUPPORT_REVIEW, ticket, idem, actor, TenantContext.traceId(), variables, target);
  }

  private boolean reviewable(WorkflowDefinition definition, Map<String, Object> variables) {
    JsonNode body = tree(definition.getDefinitionJson());
    if (!WorkflowGraph.requested(body)) return false;
    for (JsonNode node : body.path("nodes")) if ("COMMAND".equals(node.path("type").asText())) return false;
    return WorkflowGraph.read(body).selectedPath(mapper.valueToTree(variables)).stream()
        .anyMatch(node -> node.type() == WorkflowGraph.Type.APPROVAL);
  }

  /** Starts the common, non-executable lifecycle workflow used to correlate every command. */
  @Transactional
  public WorkflowInstance startLifecycle(String commandKey, String businessKind, String action, String actor,
      String trace) {
    long t = tenant();
    if (definitions.findByTenantIdAndWorkflowKeyAndVersion(t, LIFECYCLE, 1).isEmpty())
      publish(LIFECYCLE, 1,
          Map.of("nodes", List.of(Map.of("key", "lifecycle", "type", "ACTION", "action", "correlate"))), actor);
    return createInstance(LIFECYCLE, 1, LIFECYCLE, commandKey, LIFECYCLE + ":" + commandKey, actor,
        trace, Map.of("resourceKind", Objects.toString(businessKind, ""), "action", Objects.toString(action, "")));
  }

  public List<WorkflowInstance> list() {
    return instances.findByTenantIdOrderByCreatedAtDesc(tenant());
  }

  public WorkflowInstance get(long id) {
    return instances.findByTenantIdAndId(tenant(), id)
        .orElseThrow(() -> new IllegalArgumentException("workflow instance not found"));
  }

  @Transactional
  public WorkflowInstance markLifecycleStatus(long id, String status, String error) {
    WorkflowInstance i = lock(id);
    if (Set.of("SUCCEEDED", "FAILED", "COMPENSATED").contains(i.getStatus()) && !"RUNNING".equals(status)) return i;
    i.setStatus(status);
    i.setLastError(error);
    i.setFailureClass(error == null ? null : "COMMAND_FAILURE");
    i.setUpdatedAt(Instant.now());
    return instances.saveAndFlush(i);
  }

  public List<WorkflowTask> taskList(long id) {
    get(id);
    return tasks.findByTenantIdAndInstanceIdOrderByIdAsc(tenant(), id);
  }

  /** Backwards-compatible decision entry point without a reason or proxy. */
  @Transactional
  public WorkflowInstance decide(long id, boolean approve, String actor) {
    return decide(id, approve, actor, null, null, null);
  }

  /**
   * Records an approval decision. When the node requires several approvals the instance
   * stays PENDING until the countersign threshold is met; a rejection fails the instance
   * immediately. All decisions are appended to the node's decision log.
   */
  @Transactional
  public WorkflowInstance decide(long id, boolean approve, String actor, String reason, String proxyFor, String nodeKey) {
    WorkflowInstance i = lock(id);
    if (LIFECYCLE.equals(i.getBusinessType())) throw new OperationConflictException("Lifecycle workflows are controlled by their command");
    if (!"PENDING".equals(i.getStatus())) return i;
    requireFrozen(i);
    List<WorkflowTask> approvals = approvalTasks(i);
    if (approvals.stream().map(WorkflowTask::getNodeKey).distinct().count() != approvals.size())
      throw new OperationConflictException("Workflow approval nodes are ambiguous");
    WorkflowTask task = pendingApproval(approvals);
    Instant now = Instant.now();
    if (expired(i.getDeadlineAt(), now) || (task != null && expired(taskDeadline(task), now))) return expire(i, task, now);
    if (task == null) throw new OperationConflictException("Workflow has no pending approval task");
    if ((nodeKey == null && approvals.size() > 1) || (nodeKey != null && !nodeKey.equals(task.getNodeKey())))
      throw new OperationConflictException("Workflow approval node changed. Refresh before deciding");
    if (actor == null || actor.isBlank() || actor.equals(i.getActor()))
      throw new IllegalArgumentException("submitter cannot approve own workflow");
    if (proxyFor != null && !proxyFor.isBlank()) throw new AccessDeniedException("Workflow proxy authority is unavailable");
    escalation.apply(i, task, now);
    requireAssignment(i, task, actor);
    if (recordedVote(task, approve, actor, reason, now)) return i;

    if (!approve) {
      task.setStatus("REJECTED");
      task.setFinishedAt(now);
      i.setStatus("REJECTED");
      i.setUpdatedAt(now);
      audit.record(actor, "WORKFLOW_REJECTED", String.valueOf(id), "node=" + task.getNodeKey());
      return i;
    }
    task.setApprovalsReceived(task.getApprovalsReceived() + 1);
    audit.record(actor, "WORKFLOW_APPROVAL_RECORDED", String.valueOf(id),
        "node=" + task.getNodeKey() + ",received=" + task.getApprovalsReceived() + ",required=" + task.getApprovalsRequired());
    if (task.getApprovalsReceived() < task.getApprovalsRequired()) return i;
    task.setStatus("APPROVED");
    task.setFinishedAt(now);
    if (GRAPH.equals(i.getRuntimeMode())) {
      advanceGraph(i, tasks.findByTenantIdAndInstanceIdOrderByIdAsc(tenant(), id), now);
      return i;
    }
    WorkflowTask next = pendingApproval(approvals);
    if (next != null) {
      activate(i, next, now);
      return i;
    }
    i.setStatus("APPROVED");
    i.setCurrentNode(null);
    i.setUpdatedAt(now);
    audit.record(actor, "WORKFLOW_APPROVED", String.valueOf(id), "decision recorded");
    // The approval request only enqueues work; the worker performs the side effect.
    outbox.enqueue("workflow", String.valueOf(id), "WORKFLOW_EXECUTE", Map.of("workflowInstanceId", id),
        "workflow:execute:" + id, actor, i.getTraceId());
    return i;
  }

  /** Adds an additional approver identity to a countersign node. */
  @Transactional
  public WorkflowTask addApprover(long instanceId, String nodeKey, String approver, String actor) {
    WorkflowInstance instance = lock(instanceId);
    if (LIFECYCLE.equals(instance.getBusinessType()) || !"PENDING".equals(instance.getStatus()))
      throw new OperationConflictException("Workflow cannot change its approval assignment");
    if (approver == null || approver.isBlank() || approver.length() > 100)
      throw new IllegalArgumentException("Approver is required");
    WorkflowTask task = tasks.findByTenantIdAndInstanceIdAndStatus(tenant(), instanceId, "PENDING").stream()
        .filter(candidate -> nodeKey == null || nodeKey.equals(candidate.getNodeKey())).findFirst()
        .orElseThrow(() -> new IllegalArgumentException("Workflow has no pending approval task"));
    if (!Set.of("APPROVAL", "ACTION").contains(task.getNodeType()) || task.getApprovalsReceived() != 0)
      throw new OperationConflictException("Workflow approval assignment has already been decided");
    Set<String> approvers = new LinkedHashSet<>(
        readList(task.getApproversJson()).stream().map(String::valueOf).toList());
    if (!approvers.add(approver)) return task;
    task.setApproversJson(write(new ArrayList<>(approvers)));
    task.setApprovalsRequired(Math.max(task.getApprovalsRequired(), approvers.size()));
    audit.record(actor, "WORKFLOW_APPROVER_ADDED", String.valueOf(instanceId), "approver=" + approver);
    return tasks.save(task);
  }

  @Transactional
  public void handleEvent(OutboxEvent event) {
    if (!"workflow".equals(event.getAggregateType())) return;
    if ("WORKFLOW_COMMAND_READY".equals(event.getEventType())) {
      acceptCommand(event);
      return;
    }
    if (!"WORKFLOW_EXECUTE".equals(event.getEventType())) return;
    WorkflowInstance i = lock(Long.parseLong(event.getAggregateId()));
    if (!"APPROVED".equals(i.getStatus()) || LIFECYCLE.equals(i.getBusinessType())) return;
    requireFrozen(i);
    Instant now = Instant.now();
    if (expired(i.getDeadlineAt(), now)) {
      expire(i, null, now);
      return;
    }
    if (currentApprovalTask(i) != null) throw new OperationConflictException("Workflow approvals are incomplete");
    List<WorkflowTask> runTasks = tasks.findByTenantIdAndInstanceIdOrderByIdAsc(tenant(), i.getId());
    if (runTasks.stream().anyMatch(task -> !Set.of("APPROVAL", "ACTION", "END").contains(task.getNodeType()))) {
      i.setStatus("MANUAL_REVIEW");
      i.setLastError("Workflow contains nodes that require the controlled execution runtime");
      i.setUpdatedAt(now);
      audit.record("workflow", "WORKFLOW_MANUAL_REVIEW", i.getId().toString(), "unsupported runtime node");
      return;
    }
    for (WorkflowTask task : runTasks) {
      if (Set.of("PENDING", "APPROVED", "ESCALATED").contains(task.getStatus())) {
        task.setStatus("SUCCEEDED");
        task.setAttemptCount(task.getAttemptCount() + 1);
        if (task.getStartedAt() == null) task.setStartedAt(now);
        task.setFinishedAt(now);
        task.setUpdatedAt(now);
      }
    }
    i.setStatus("SUCCEEDED");
    i.setUpdatedAt(now);
    audit.record(i.getActor(), "WORKFLOW_EXECUTED", String.valueOf(i.getId()), "completed=true");
  }

  private WorkflowInstance lock(long id) {
    return instances.lockInstance(tenant(), id).orElseThrow(() -> new IllegalArgumentException("workflow instance not found"));
  }

  private void acceptCommand(OutboxEvent event) {
    WorkflowInstance instance = lock(Long.parseLong(event.getAggregateId()));
    if (!"WAITING_COMMAND".equals(instance.getStatus())) return;
    String nodeKey = tree(event.getPayload()).path("nodeKey").asText();
    if (!nodeKey.equals(instance.getCurrentNode())) return;
    WorkflowTask task = currentCommand(instance);
    if (!"COMMAND_READY".equals(task.getStatus()) || task.getCommandTaskId() != null) return;
    requireFrozen(instance);
    Instant now = Instant.now();
    if (expired(instance.getDeadlineAt(), now)) {
      expire(instance, task, now);
      return;
    }
    if (instance.getCommandRequesterId() == null || !Objects.equals(task.getCommandPlanHash(), planHash(instance, task)))
      throw new OperationConflictException("Workflow command plan changed after submission");
    var plan = mapper.convertValue(tree(task.getInputJson()), WorkflowCommandSteps.Plan.class);
    OperationTask child = workflowCommands.submit(instance, instance.getCommandRequesterId(), plan);
    task.setCommandTaskId(child.getId());
    task.setStatus("WAITING_COMMAND");
    task.setAttemptCount(1);
    task.setUpdatedAt(now);
    audit.record("workflow", "WORKFLOW_COMMAND_LINKED", instance.getId().toString(),
        "node=" + nodeKey + ",commandTaskId=" + child.getId());
  }

  @Transactional
  public void reconcileProgress(long id) {
    WorkflowInstance instance = lock(id);
    Instant now = Instant.now();
    if ("PENDING".equals(instance.getStatus()) && !LIFECYCLE.equals(instance.getBusinessType())) {
      WorkflowTask active = currentApprovalTask(instance);
      if (expired(instance.getDeadlineAt(), now) || (active != null && expired(taskDeadline(active), now))) expire(instance, active, now);
      else if (active != null && "GRAPH".equals(instance.getRuntimeMode())) {
        requireFrozen(instance);
        escalation.apply(instance, active, now);
      }
      return;
    }
    if (!Set.of("WAITING_COMMAND", "COMMAND_REVIEW").contains(instance.getStatus())) return;
    requireFrozen(instance);
    WorkflowTask task = currentCommand(instance);
    boolean expired = expired(instance.getDeadlineAt(), now);
    if (task.getCommandTaskId() == null) {
      if (expired) expire(instance, task, now);
      else if ("DEAD_LETTER".equals(outbox.deliveryStatus(commandEventKey(instance, task))))
        commandReview(instance, task, "MANUAL_REVIEW", "Command could not be accepted", now);
      return;
    }
    OperationTask child = workflowCommands.command(task.getCommandTaskId());
    if (OperationTask.MANUAL_REVIEW.equals(child.getStatus()) || OperationTask.PARTIAL_FAILED.equals(child.getStatus())) {
      commandReview(instance, task, "COMMAND_REVIEW", "Command outcome needs review", now);
      return;
    }
    if (expired && !OperationTask.RUNNING.equals(child.getStatus())) {
      expire(instance, task, now);
      return;
    }
    if (!CommandEngineService.TERMINAL.contains(child.getStatus())) return;
    task.setOutputJson(write(Map.of("commandTaskId", child.getId(), "operationId", child.getOperationId(), "status", child.getStatus())));
    task.setFinishedAt(now);
    task.setUpdatedAt(now);
    if (OperationTask.SUCCEEDED.equals(child.getStatus())) {
      task.setStatus("SUCCEEDED");
      audit.record("workflow", "WORKFLOW_COMMAND_COMPLETED", instance.getId().toString(),
          "node=" + task.getNodeKey() + ",commandTaskId=" + child.getId());
      advanceGraph(instance, tasks.findByTenantIdAndInstanceIdOrderByIdAsc(tenant(), id), now);
    } else {
      task.setStatus("FAILED");
      instance.setStatus("FAILED");
      instance.setLastError("Linked command did not succeed");
      instance.setUpdatedAt(now);
      audit.record("workflow", "WORKFLOW_COMMAND_FAILED", instance.getId().toString(), "commandTaskId=" + child.getId());
    }
  }

  private WorkflowTask currentCommand(WorkflowInstance instance) {
    return tasks.findByTenantIdAndInstanceIdOrderByIdAsc(tenant(), instance.getId()).stream()
        .filter(task -> "COMMAND".equals(task.getNodeType()) && task.getNodeKey().equals(instance.getCurrentNode()))
        .findFirst().orElseThrow(() -> new OperationConflictException("Workflow command node is unavailable"));
  }

  private void commandReview(WorkflowInstance instance, WorkflowTask task, String status, String error, Instant now) {
    if (status.equals(instance.getStatus())) return;
    instance.setStatus(status);
    instance.setLastError(error);
    instance.setUpdatedAt(now);
    task.setStatus("MANUAL_REVIEW");
    task.setLastError(error);
    task.setUpdatedAt(now);
    audit.record("workflow", "WORKFLOW_COMMAND_REVIEW", instance.getId().toString(), "node=" + task.getNodeKey());
  }

  private static String commandEventKey(WorkflowInstance instance, WorkflowTask task) {
    return "workflow:command:" + instance.getId() + ":" + task.getNodeKey();
  }

  private String planHash(WorkflowInstance instance, WorkflowTask task) {
    return sha256(write(Arrays.asList(instance.getId(), instance.getCommandRequesterId(), task.getNodeKey(), task.getInputJson())));
  }

  private void requireFrozen(WorkflowInstance instance) {
    if (instance.getDefinitionHash() != null) {
      WorkflowDefinition definition = definitions.findByTenantIdAndId(tenant(), instance.getDefinitionId())
          .orElseThrow(() -> new OperationConflictException("Workflow definition is unavailable"));
      if (instance.getDefinitionVersion() != definition.getVersion()
          || GRAPH.equals(instance.getRuntimeMode()) != WorkflowGraph.requested(tree(definition.getDefinitionJson()))
          || !instance.getDefinitionHash().equals(sha256(definition.getDefinitionJson())))
        throw new OperationConflictException("Workflow definition changed after submission");
    }
    if (instance.getRequestHash() != null && !instance.getRequestHash().equals(requestHash(instance)))
      throw new OperationConflictException("Workflow inputs changed after submission");
  }

  private boolean recordedVote(WorkflowTask task, boolean approve, String actor, String reason, Instant now) {
    if (reason != null && reason.length() > 240) throw new IllegalArgumentException("Approval reason is too long");
    List<Object> decisions = readList(task.getDecisionsJson());
    for (Object item : decisions) {
      if (!(item instanceof Map<?, ?> vote)) throw new IllegalStateException("Workflow decision history is invalid");
      if (actor.equals(vote.get("actor")) || actor.equals(vote.get("effectiveActor"))) {
        if (!Objects.equals(approve, vote.get("approve"))) throw new OperationConflictException("Approval vote was already recorded");
        return true;
      }
    }
    Map<String, Object> vote = new LinkedHashMap<>();
    vote.put("actor", actor);
    vote.put("effectiveActor", actor);
    vote.put("approve", approve);
    vote.put("reason", reason);
    vote.put("at", now.toString());
    decisions.add(vote);
    String json = write(decisions);
    if (json.length() > 4000) throw new OperationConflictException("Workflow decision history is full");
    task.setDecisionsJson(json);
    return false;
  }

  private void requireAssignment(WorkflowInstance instance, WorkflowTask task, String actor) {
    if (escalation.roleCanApprove(instance, task, actor)) return;
    List<Object> approvers = readList(task.getApproversJson());
    if (!approvers.isEmpty() && !approvers.contains(actor)) throw new AccessDeniedException("Workflow approval is assigned to other users");
    if (task.getAssigneeTeamId() == null) return;
    long t = tenant();
    Long team = task.getAssigneeTeamId();
    boolean assigned = teams.findByTenantIdAndId(t, team).filter(Team::isEnabled).isPresent()
        && users.findByUsernameAndTenantId(actor, t).filter(User::isEnabled)
            .flatMap(user -> teamMembers.findByTenantIdAndTeamIdAndUserId(t, team, user.getId()))
            .filter(TeamMember::isEnabled).isPresent();
    if (!assigned) throw new AccessDeniedException("Workflow approval requires membership of the assigned team");
  }

  private static void activate(WorkflowInstance instance, WorkflowTask task, Instant now) {
    instance.setCurrentNode(task.getNodeKey());
    instance.setUpdatedAt(now);
    task.setStartedAt(now);
    task.setUpdatedAt(now);
  }

  private void advanceGraph(WorkflowInstance instance, List<WorkflowTask> runTasks, Instant now) {
    instance.setLastError(null);
    for (WorkflowTask task : runTasks) {
      if (!"WAITING".equals(task.getStatus())) continue;
      if (isApproval(task)) {
        task.setStatus("PENDING");
        instance.setStatus("PENDING");
        activate(instance, task, now);
        return;
      }
      if ("COMMAND".equals(task.getNodeType())) {
        task.setStatus("COMMAND_READY");
        instance.setStatus("WAITING_COMMAND");
        activate(instance, task, now);
        outbox.enqueue("workflow", instance.getId().toString(), "WORKFLOW_COMMAND_READY",
            Map.of("nodeKey", task.getNodeKey()), commandEventKey(instance, task), instance.getActor(), instance.getTraceId());
        return;
      }
      task.setStatus("SUCCEEDED");
      task.setAttemptCount(1);
      task.setStartedAt(now);
      task.setFinishedAt(now);
      task.setUpdatedAt(now);
      audit.record(instance.getActor(), "WORKFLOW_NODE_COMPLETED", instance.getId().toString(), "node=" + task.getNodeKey());
    }
    instance.setCurrentNode(null);
    instance.setStatus("SUCCEEDED");
    instance.setUpdatedAt(now);
    audit.record(instance.getActor(), "WORKFLOW_EXECUTED", instance.getId().toString(), "completed=true");
  }

  private WorkflowInstance expire(WorkflowInstance instance, WorkflowTask task, Instant now) {
    if (task != null) {
      task.setStatus("EXPIRED");
      task.setFinishedAt(now);
      task.setUpdatedAt(now);
    }
    instance.setStatus("EXPIRED");
    instance.setLastError("Workflow approval or execution deadline exceeded");
    instance.setUpdatedAt(now);
    audit.record("workflow", "WORKFLOW_EXPIRED", instance.getId().toString(), "deadline exceeded");
    return instance;
  }

  private static boolean expired(Instant deadline, Instant now) {
    return deadline != null && !now.isBefore(deadline);
  }

  private static Instant taskDeadline(WorkflowTask task) {
    Integer seconds = task.getMaxExecutionSeconds();
    return seconds == null || seconds <= 0 || task.getStartedAt() == null ? null : task.getStartedAt().plusSeconds(seconds);
  }

  private static int deadlineSeconds(JsonNode definition) {
    JsonNode timeout = definition.path("deadlineSeconds");
    if (timeout.isMissingNode()) return 0;
    if (!timeout.isIntegralNumber() || !timeout.canConvertToInt() || timeout.asInt() < 1 || timeout.asInt() > 2_592_000)
      throw new IllegalArgumentException("Workflow deadlineSeconds must be between 1 and 2592000");
    return timeout.asInt();
  }

  private static void validateNodes(JsonNode nodes) {
    if (!nodes.isArray() || nodes.size() == 0) throw new IllegalArgumentException("Workflow requires nodes");
    Set<String> names = new HashSet<>();
    for (JsonNode node : nodes) {
      String key = node.path("key").asText("approval");
      if (!node.isObject() || key.isBlank() || key.length() > 100 || !names.add(key))
        throw new IllegalArgumentException("Workflow node keys must be valid and unique");
    }
  }

  private WorkflowTask currentApprovalTask(WorkflowInstance instance) {
    return pendingApproval(approvalTasks(instance));
  }

  private static WorkflowTask pendingApproval(List<WorkflowTask> approvals) {
    return approvals.stream()
        .filter(task -> Set.of("PENDING", "ESCALATED").contains(task.getStatus()))
        .findFirst().orElse(null);
  }

  private List<WorkflowTask> approvalTasks(WorkflowInstance instance) {
    return tasks.findByTenantIdAndInstanceIdOrderByIdAsc(tenant(), instance.getId()).stream()
        .filter(WorkflowService::isApproval).toList();
  }

  private static boolean isApproval(WorkflowTask task) {
    return Set.of("APPROVAL", "ACTION").contains(task.getNodeType());
  }

  private List<WorkflowTask> createTasks(WorkflowInstance instance, List<JsonNode> nodes, String variables, boolean graph) {
    List<WorkflowTask> created = new ArrayList<>();
    for (JsonNode node : nodes) {
      WorkflowTask task = new WorkflowTask();
      task.setTenantId(tenant());
      task.setInstanceId(instance.getId());
      task.setNodeKey(node.path("key").asText("approval"));
      task.setNodeType(node.path("type").asText("APPROVAL").toUpperCase(Locale.ROOT));
      if (graph) task.setStatus("WAITING");
      task.setApprovalsRequired(Math.max(1, node.path("approvalsRequired").asInt(1)));
      if (node.has("approvers") && node.get("approvers").isArray()) {
        List<Object> approvers = new ArrayList<>();
        node.get("approvers").forEach(entry -> approvers.add(entry.asText()));
        task.setApproversJson(write(approvers));
      }
      if (node.has("assigneeTeamId")) task.setAssigneeTeamId(node.get("assigneeTeamId").asLong());
      if (node.has("escalateAfterSeconds")) task.setEscalateAfterSeconds(node.get("escalateAfterSeconds").asInt());
      if (node.has("escalateToRole")) task.setEscalateToRole(node.get("escalateToRole").asText());
      if (node.has("maxExecutionSeconds")) task.setMaxExecutionSeconds(node.get("maxExecutionSeconds").asInt());
      if (!graph) task.setInputJson(variables);
      if (graph && "COMMAND".equals(task.getNodeType())) {
        String plan = write(workflowCommands.prepare(instance, node, tree(variables)));
        if (plan.length() > 4000) throw new IllegalArgumentException("Workflow command inputs exceed the stored plan limit");
        task.setInputJson(plan);
        task.setCommandPlanHash(planHash(instance, task));
      }
      created.add(tasks.save(task));
    }
    return created;
  }

  private List<Object> readList(String json) {
    if (json == null || json.isBlank()) return new ArrayList<>();
    try {
      return new ArrayList<>(mapper.readValue(json, List.class));
    } catch (Exception e) {
      throw new IllegalStateException("Workflow approval history or assignment is invalid");
    }
  }

  private String write(Object value) {
    try {
      return mapper.writer().with(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS)
          .writeValueAsString(value == null ? Map.of() : value);
    } catch (Exception e) {
      throw new IllegalArgumentException("workflow definition is invalid");
    }
  }

  private JsonNode tree(String json) {
    try {
      return mapper.readTree(json == null ? "{}" : json);
    } catch (Exception e) {
      throw new IllegalArgumentException("Workflow JSON is invalid");
    }
  }

  private String requestHash(WorkflowInstance instance) {
    return requestHash(instance.getDefinitionId(), instance.getBusinessType(), instance.getBusinessKey(), instance.getActor(),
        instance.getVariablesJson(), instance.getGameId(), instance.getEnvironmentId(), instance.getZoneId());
  }

  private String requestHash(Long definitionId, String businessType, String businessKey, String actor, String variables,
      Long gameId, Long environmentId, Long zoneId) {
    return sha256(write(Arrays.asList(definitionId, businessType, businessKey, actor, gameId, environmentId, zoneId,
        mapper.convertValue(tree(variables), Object.class))));
  }

  private String sha256(String value) {
    try {
      byte[] digest = java.security.MessageDigest.getInstance("SHA-256")
          .digest(value.getBytes(java.nio.charset.StandardCharsets.UTF_8));
      StringBuilder builder = new StringBuilder();
      for (byte b : digest) builder.append(String.format("%02x", b));
      return builder.toString();
    } catch (Exception e) {
      throw new IllegalStateException(e);
    }
  }
}
