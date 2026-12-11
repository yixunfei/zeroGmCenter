package com.gmweb.service;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** A bounded, acyclic workflow whose conditions read only frozen input fields. */
final class WorkflowGraph {
  enum Type { START, CONDITION, APPROVAL, COMMAND, END }

  enum Operator { EQ, NE, EXISTS }

  record Condition(String field, Operator operator, JsonNode value) {
    boolean matches(JsonNode variables) {
      JsonNode input = variables.path(field);
      if (operator == Operator.EXISTS) return !input.isMissingNode();
      if (input.isMissingNode() || !input.isValueNode()) return false;
      boolean equal = input.isNumber() && value.isNumber()
          ? input.decimalValue().compareTo(value.decimalValue()) == 0 : input.equals(value);
      return operator == Operator.EQ ? equal : !equal;
    }
  }

  record Node(String key, Type type, JsonNode config, List<String> edges, Condition condition) {
    String next(JsonNode variables) {
      if (edges.isEmpty()) return null;
      return edges.get(condition == null || condition.matches(variables) ? 0 : 1);
    }
  }

  private final String start;
  private final Map<String, Node> nodes;

  private WorkflowGraph(String start, Map<String, Node> nodes) {
    this.start = start;
    this.nodes = Map.copyOf(nodes);
  }

  static boolean requested(JsonNode definition) {
    return "GRAPH".equals(definition.path("runtime").asText());
  }

  static WorkflowGraph read(JsonNode definition) {
    JsonNode entries = definition.path("nodes");
    if (!entries.isArray() || entries.size() < 2 || entries.size() > 64)
      throw new IllegalArgumentException("Workflow graph must have between 2 and 64 nodes");
    String start = null;
    Map<String, Node> nodes = new LinkedHashMap<>();
    for (JsonNode raw : entries) {
      Node node = readNode(raw);
      if (nodes.putIfAbsent(node.key(), node) != null) throw new IllegalArgumentException("Duplicate workflow node key");
      if (node.type() == Type.START) {
        if (start != null) throw new IllegalArgumentException("Workflow graph must have one START node");
        start = node.key();
      }
    }
    if (start == null) throw new IllegalArgumentException("Workflow graph requires a START node");
    Set<String> checked = new HashSet<>();
    checkFrom(start, nodes, checked, new HashSet<>());
    if (checked.size() != nodes.size()) throw new IllegalArgumentException("Workflow graph contains unreachable nodes");
    return new WorkflowGraph(start, nodes);
  }

  List<Node> selectedPath(JsonNode variables) {
    List<Node> selected = new ArrayList<>();
    for (String key = start; key != null; ) {
      Node node = nodes.get(key);
      selected.add(node);
      key = node.next(variables);
    }
    return List.copyOf(selected);
  }

  private static void checkFrom(String key, Map<String, Node> nodes, Set<String> checked, Set<String> visiting) {
    if (checked.contains(key)) return;
    Node node = nodes.get(key);
    if (node == null) throw new IllegalArgumentException("Workflow edge references an unknown node");
    if (!visiting.add(key)) throw new IllegalArgumentException("Workflow graph contains a cycle");
    for (String next : node.edges()) checkFrom(next, nodes, checked, visiting);
    visiting.remove(key);
    checked.add(key);
  }

  private static Node readNode(JsonNode raw) {
    String key = reference(raw.path("key"));
    Type type = readEnum(Type.class, raw.path("type"), "Unsupported workflow node type");
    requireFields(raw, switch (type) {
      case START -> Set.of("key", "type", "next");
      case CONDITION -> Set.of("key", "type", "next", "condition");
      case APPROVAL -> Set.of("key", "type", "next", "approvalsRequired", "approvers", "assigneeTeamId", "maxExecutionSeconds",
          "escalateAfterSeconds", "escalateToRole");
      case COMMAND -> Set.of("key", "type", "next", "commandKey", "commandVersion", "inputs");
      case END -> Set.of("key", "type");
    });
    if (type == Type.END) {
      if (raw.has("next")) throw new IllegalArgumentException("END cannot have a successor");
      return new Node(key, type, raw, List.of(), null);
    }
    if (type == Type.APPROVAL) requireApprovalConfig(raw);
    if (type == Type.COMMAND) requireCommandConfig(raw);
    if (type != Type.CONDITION) return new Node(key, type, raw, List.of(reference(raw.path("next"))), null);
    JsonNode next = raw.path("next");
    if (!next.isObject() || next.size() != 2) throw new IllegalArgumentException("CONDITION requires true and false successors");
    JsonNode config = raw.path("condition");
    requireFields(config, Set.of("field", "operator", "value"));
    String field = config.path("field").asText("");
    if (!field.matches("[a-zA-Z][a-zA-Z0-9_]{0,63}")) throw new IllegalArgumentException("Condition requires an input field");
    Operator operator = readEnum(Operator.class, config.path("operator"), "Unsupported condition operator");
    JsonNode value = config.get("value");
    if (operator == Operator.EXISTS ? value != null : value == null || !value.isValueNode())
      throw new IllegalArgumentException("Condition value must be scalar and is only allowed for EQ or NE");
    return new Node(key, type, raw, List.of(reference(next.path("true")), reference(next.path("false"))),
        new Condition(field, operator, value));
  }

  private static void requireApprovalConfig(JsonNode node) {
    positiveInteger(node, "approvalsRequired", 10);
    positiveInteger(node, "assigneeTeamId", Long.MAX_VALUE);
    positiveInteger(node, "maxExecutionSeconds", 2_592_000);
    positiveInteger(node, "escalateAfterSeconds", 2_592_000);
    boolean escalation = node.has("escalateAfterSeconds");
    JsonNode role = node.path("escalateToRole");
    if (escalation != !role.isMissingNode() || (escalation && (!role.isTextual() || role.textValue().isBlank()
        || role.textValue().length() > 80 || role.textValue().codePoints().anyMatch(cp -> Character.isISOControl(cp) || Character.isWhitespace(cp)))))
      throw new IllegalArgumentException("Workflow escalation requires an interval and a valid role key");
    if (escalation && !node.has("approvers") && !node.has("assigneeTeamId"))
      throw new IllegalArgumentException("Workflow escalation requires an initial approval assignment");
    JsonNode approvers = node.path("approvers");
    if (approvers.isMissingNode()) return;
    if (!approvers.isArray() || approvers.isEmpty() || approvers.size() > 10)
      throw new IllegalArgumentException("Workflow approvers must be a list of one to ten identities");
    Set<String> names = new HashSet<>();
    for (JsonNode value : approvers) {
      if (!value.isTextual() || value.textValue().isBlank() || value.textValue().length() > 100 || !names.add(value.textValue()))
        throw new IllegalArgumentException("Workflow approvers must be valid and unique");
    }
    if (node.path("approvalsRequired").asInt(1) > names.size()) throw new IllegalArgumentException("Not enough assigned workflow approvers");
  }

  private static void requireCommandConfig(JsonNode node) {
    String command = node.path("commandKey").asText("");
    JsonNode version = node.path("commandVersion");
    if (!command.matches("[a-zA-Z0-9][a-zA-Z0-9._:-]{0,159}") || !version.isIntegralNumber()
        || !version.canConvertToLong() || version.longValue() < 0)
      throw new IllegalArgumentException("Workflow command requires a published command key and version");
    JsonNode inputs = node.path("inputs");
    if (inputs.isMissingNode()) return;
    if (!inputs.isObject() || inputs.size() > 64) throw new IllegalArgumentException("Workflow command inputs must be field bindings");
    inputs.fields().forEachRemaining(binding -> {
      if (!binding.getKey().matches("[a-zA-Z][a-zA-Z0-9_]{0,63}")
          || !binding.getValue().isTextual() || !binding.getValue().textValue().matches("[a-zA-Z][a-zA-Z0-9_]{0,63}"))
        throw new IllegalArgumentException("Workflow command input binding is invalid");
    });
  }

  private static void positiveInteger(JsonNode node, String field, long maximum) {
    JsonNode value = node.path(field);
    if (!value.isMissingNode() && (!value.isIntegralNumber() || !value.canConvertToLong()
        || value.longValue() < 1 || value.longValue() > maximum)) throw new IllegalArgumentException("Invalid workflow " + field);
  }

  private static void requireFields(JsonNode node, Set<String> allowed) {
    if (!node.isObject()) throw new IllegalArgumentException("Workflow configuration must be an object");
    node.fieldNames().forEachRemaining(field -> {
      if (!allowed.contains(field)) throw new IllegalArgumentException("Unsupported workflow field");
    });
  }

  private static String reference(JsonNode value) {
    if (!value.isTextual() || !value.textValue().matches("[a-zA-Z0-9][a-zA-Z0-9._-]{0,99}"))
      throw new IllegalArgumentException("Workflow node reference is invalid");
    return value.textValue();
  }

  private static <T extends Enum<T>> T readEnum(Class<T> type, JsonNode value, String message) {
    try {
      return Enum.valueOf(type, value.asText(""));
    } catch (IllegalArgumentException invalid) {
      throw new IllegalArgumentException(message);
    }
  }
}
