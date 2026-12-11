package com.gmweb.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.gmweb.model.WorkflowDefinition;
import com.gmweb.model.WorkflowInstance;
import com.gmweb.model.WorkflowTask;
import com.gmweb.repo.WorkflowDefinitionRepository;
import com.gmweb.repo.WorkflowInstanceRepository;
import com.gmweb.repo.WorkflowTaskRepository;
import com.gmweb.security.TenantContext;
import org.springframework.stereotype.Service;

import java.util.*;

/** Read models for versioned workflow definitions and persisted execution timelines. */
@Service
public class WorkflowDefinitionService {
  public static final Set<String> NODE_TYPES = Set.of("APPROVAL", "CONDITION", "PARALLEL", "WAIT", "TIMER",
      "COMMAND", "WEBHOOK", "NOTIFICATION", "COMPENSATION", "ACTION", "END");

  private final WorkflowDefinitionRepository definitions;
  private final WorkflowInstanceRepository instances;
  private final WorkflowTaskRepository tasks;
  private final ObjectMapper mapper;

  public WorkflowDefinitionService(WorkflowDefinitionRepository definitions, WorkflowInstanceRepository instances,
      WorkflowTaskRepository tasks, ObjectMapper mapper) {
    this.definitions = definitions;
    this.instances = instances;
    this.tasks = tasks;
    this.mapper = mapper;
  }

  private long tenant() {
    return TenantContext.require();
  }

  public List<WorkflowDefinition> definitions() {
    return definitions.findByTenantIdOrderByWorkflowKeyAscVersionAsc(tenant()).stream()
        .sorted(Comparator.comparing(WorkflowDefinition::getWorkflowKey).thenComparing(WorkflowDefinition::getVersion))
        .toList();
  }

  public Map<String, Object> plan(WorkflowDefinition definition) {
    try {
      com.fasterxml.jackson.databind.JsonNode root = mapper.readTree(definition.getDefinitionJson());
      boolean graph = WorkflowGraph.requested(root);
      List<Map<String, Object>> nodes = new ArrayList<>();
      com.fasterxml.jackson.databind.JsonNode values = root.path("nodes");
      if (values.isArray()) for (com.fasterxml.jackson.databind.JsonNode node : values) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("key", node.path("key").asText());
        row.put("type", node.path("type").asText("APPROVAL"));
        row.put("approvalsRequired", node.path("approvalsRequired").asInt(1));
        if (node.has("approvers")) row.put("approvers", node.get("approvers"));
        if (node.has("assigneeTeamId")) row.put("assigneeTeamId", node.get("assigneeTeamId"));
        row.put("escalateAfterSeconds", node.path("escalateAfterSeconds").asInt(0));
        row.put("escalateToRole", node.has("escalateToRole") ? node.get("escalateToRole").asText() : null);
        if (graph) {
          if (node.has("next")) row.put("next", node.get("next"));
          if (node.has("condition")) row.put("condition", node.get("condition"));
        }
        nodes.add(row);
      }
      Map<String, Object> result = new LinkedHashMap<>();
      result.put("workflowKey", definition.getWorkflowKey());
      result.put("version", definition.getVersion());
      result.put("hash", definition.getDefinitionHash());
      result.put("runtime", graph ? "GRAPH" : "LEGACY");
      result.put("nodes", nodes);
      return result;
    } catch (Exception e) {
      throw new IllegalArgumentException("workflow definition is invalid");
    }
  }

  public WorkflowInstance instanceFor(long id) {
    return instances.findByTenantIdAndId(tenant(), id)
        .orElseThrow(() -> new IllegalArgumentException("Workflow instance not found"));
  }

  public Map<String, Object> timeline(long instanceId) {
    WorkflowInstance instance = instanceFor(instanceId);
    List<Map<String, Object>> events = new ArrayList<>();
    for (WorkflowTask task : tasks.findByTenantIdAndInstanceIdOrderByIdAsc(tenant(), instanceId)) {
      Map<String, Object> event = new LinkedHashMap<>();
      event.put("nodeKey", task.getNodeKey());
      event.put("nodeType", task.getNodeType());
      event.put("status", task.getStatus());
      if (task.getCommandTaskId() != null) event.put("commandTaskId", task.getCommandTaskId());
      event.put("approvalsReceived", task.getApprovalsReceived());
      event.put("approvalsRequired", task.getApprovalsRequired());
      event.put("attemptCount", task.getAttemptCount());
      event.put("decisions", readList(task.getDecisionsJson()));
      event.put("compensationState", task.getCompensationState());
      event.put("escalatedAt", task.getEscalatedAt() == null ? null : task.getEscalatedAt().toString());
      event.put("startedAt", task.getStartedAt() == null ? null : task.getStartedAt().toString());
      event.put("finishedAt", task.getFinishedAt() == null ? null : task.getFinishedAt().toString());
      event.put("lastError", task.getLastError());
      events.add(event);
    }
    Map<String, Object> result = new LinkedHashMap<>();
    result.put("instanceId", instanceId);
    result.put("status", instance.getStatus());
    result.put("businessType", instance.getBusinessType());
    result.put("businessKey", instance.getBusinessKey());
    result.put("definitionVersion", instance.getDefinitionVersion());
    result.put("traceId", instance.getTraceId());
    result.put("failureClass", instance.getFailureClass());
    result.put("lastError", instance.getLastError());
    result.put("deadlineAt", instance.getDeadlineAt() == null ? null : instance.getDeadlineAt().toString());
    result.put("events", events);
    return result;
  }

  private List<String> nextKeys(Map<String, Object> node) {
    Object next = node.get("next");
    List<String> keys = new ArrayList<>();
    if (next instanceof String text && !text.isBlank()) keys.add(text);
    else if (next instanceof Collection<?> collection) {
      for (Object item : collection) if (item != null) keys.add(String.valueOf(item));
    } else if (next instanceof Map<?, ?> map) {
      for (Object value : map.values()) if (value != null) keys.add(String.valueOf(value));
    }
    return keys;
  }

  private List<Map<String, Object>> nodes(Map<String, Object> body) {
    Object raw = body.get("nodes");
    if (!(raw instanceof List<?> list)) throw new IllegalArgumentException("Workflow definition requires nodes");
    List<Map<String, Object>> nodes = new ArrayList<>();
    for (Object item : list) {
      if (!(item instanceof Map<?, ?> map)) throw new IllegalArgumentException("Workflow node must be an object");
      Map<String, Object> node = new LinkedHashMap<>();
      map.forEach((key, value) -> node.put(String.valueOf(key), value));
      nodes.add(node);
    }
    return nodes;
  }

  private int intValue(Object value, int fallback) {
    if (value instanceof Number number) return number.intValue();
    if (value == null) return fallback;
    try {
      return Integer.parseInt(String.valueOf(value));
    } catch (NumberFormatException e) {
      throw new IllegalArgumentException("Expected a number but received: " + value);
    }
  }

  private List<Object> readList(String json) {
    if (json == null || json.isBlank()) return List.of();
    try {
      return mapper.readValue(json, List.class);
    } catch (Exception e) {
      return List.of();
    }
  }

  private String write(Object value) {
    try {
      return mapper.writeValueAsString(value == null ? Map.of() : value);
    } catch (Exception e) {
      throw new IllegalArgumentException("Workflow definition is not serializable");
    }
  }

  @SuppressWarnings("unchecked")
  private Map<String, Object> read(String json) {
    try {
      return mapper.readValue(json == null ? "{}" : json, Map.class);
    } catch (Exception e) {
      throw new IllegalArgumentException("Workflow definition is invalid");
    }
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
