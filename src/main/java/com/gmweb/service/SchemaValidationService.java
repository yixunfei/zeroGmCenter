package com.gmweb.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.networknt.schema.JsonSchema;
import com.networknt.schema.JsonSchemaFactory;
import com.networknt.schema.SpecVersion;
import com.networknt.schema.ValidationMessage;
import org.springframework.stereotype.Service;

import java.util.*;

/**
 * Validates resource-definition schemas and payloads against JSON Schema 2020-12
 * (roadmap 4.2). Defaults, enums and required fields are enforced by the schema itself;
 * a malformed schema is rejected rather than silently skipped.
 */
@Service
public class SchemaValidationService {
  private final ObjectMapper mapper;
  private final JsonSchemaFactory factory = JsonSchemaFactory.getInstance(SpecVersion.VersionFlag.V202012);

  public SchemaValidationService(ObjectMapper mapper) {
    this.mapper = mapper;
  }

  public record ValidationResult(boolean valid, List<String> errors, Map<String, Object> defaults) {}

  public ValidationResult validateSchema(String schemaJson) {
    try {
      JsonNode schema = mapper.readTree(schemaJson == null || schemaJson.isBlank() ? "{}" : schemaJson);
      if (!schema.isObject()) return new ValidationResult(false, List.of("Schema must be a JSON object"), Map.of());
      if (schema.has("type") && !schema.get("type").isTextual()) return new ValidationResult(false, List.of("Schema type must be a string"), Map.of());
      factory.getSchema(schema);
      return new ValidationResult(true, List.of(), Map.of());
    } catch (Exception e) {
      return new ValidationResult(false, List.of("Schema is not a valid JSON Schema 2020-12 document"), Map.of());
    }
  }

  public ValidationResult validatePayload(String schemaJson, String payloadJson) {
    try {
      JsonNode schemaNode = mapper.readTree(schemaJson == null || schemaJson.isBlank() ? "{}" : schemaJson);
      JsonSchema schema = factory.getSchema(schemaNode);
      JsonNode payload = mapper.readTree(payloadJson == null || payloadJson.isBlank() ? "{}" : payloadJson);
      Set<ValidationMessage> messages = schema.validate(payload);
      if (messages.isEmpty()) return new ValidationResult(true, List.of(), applyDefaults(schemaNode, payload));
      List<String> errors = new ArrayList<>();
      for (ValidationMessage message : messages) errors.add(message.getMessage());
      Collections.sort(errors);
      return new ValidationResult(false, errors, Map.of());
    } catch (Exception e) {
      return new ValidationResult(false, List.of("Payload is not valid JSON"), Map.of());
    }
  }

  /** Applies schema-declared defaults so callers can persist a normalized payload. */
  private Map<String, Object> applyDefaults(JsonNode schema, JsonNode payload) {
    Map<String, Object> result = new LinkedHashMap<>();
    JsonNode properties = schema.path("properties");
    if (!properties.isObject()) return result;
    Iterator<String> names = properties.fieldNames();
    while (names.hasNext()) {
      String name = names.next();
      JsonNode declared = properties.get(name);
      JsonNode value = payload.get(name);
      if (value == null || value.isNull()) {
        if (declared.has("default")) result.put(name, mapper.convertValue(declared.get("default"), Object.class));
      } else {
        result.put(name, mapper.convertValue(value, Object.class));
      }
    }
    return result;
  }

  /** Fields the schema marks as sensitive; used to drive masking policy defaults. */
  public List<String> sensitiveFields(String schemaJson) {
    try {
      JsonNode schema = mapper.readTree(schemaJson == null || schemaJson.isBlank() ? "{}" : schemaJson);
      List<String> sensitive = new ArrayList<>();
      JsonNode properties = schema.path("properties");
      if (properties.isObject()) {
        Iterator<String> names = properties.fieldNames();
        while (names.hasNext()) {
          String name = names.next();
          JsonNode declared = properties.get(name);
          if (declared.path("sensitive").asBoolean(false) || declared.path("x-sensitive").asBoolean(false)) {
            sensitive.add(name);
          }
        }
      }
      Collections.sort(sensitive);
      return sensitive;
    } catch (Exception e) {
      return List.of();
    }
  }

  List<String> reviewableScalars(String schemaJson) {
    try {
      JsonNode properties = mapper.readTree(schemaJson).path("properties");
      List<String> fields = new ArrayList<>();
      properties.fields().forEachRemaining(entry -> {
        JsonNode value = entry.getValue();
        if (value.path("x-review").asBoolean(false) && !value.path(CommandTaskAttachments.SCHEMA_MARKER).asBoolean(false)
            && !value.path("sensitive").asBoolean(false)
            && !value.path("x-sensitive").asBoolean(false) && !"password".equals(value.path("format").asText())
            && Set.of("string", "integer", "number", "boolean").contains(value.path("type").asText()))
          fields.add(entry.getKey());
      });
      return fields;
    } catch (com.fasterxml.jackson.core.JsonProcessingException invalid) {
      return List.of();
    }
  }
}
