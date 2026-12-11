package com.gmweb.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.gmweb.model.*;
import com.gmweb.repo.*;
import com.gmweb.security.TenantContext;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.*;

/**
 * Resource registry and configuration release service (roadmap 4.2, META-001/META-002).
 *
 * <p>Design-time lifecycle is `DRAFT → VALIDATING → PUBLISHED → ACTIVE → RETIRED`.
 * Runtime code only ever reads the ACTIVE version, so a failed publish cannot corrupt what
 * is already running, and every task/workflow instance can pin a `definition_version`.
 */
@Service
public class ResourceRegistryService {
  public static final Set<String> KINDS = Set.of("domain-pack", "page", "query", "command", "connector",
      "notification", "policy", "report", "workflow");
  private static final Set<String> RESERVED_NAMESPACES = Set.of("core", "game", "plugin", "tenant");

  private final ResourceDefinitionRepository definitions;
  private final ResourceVersionRepository versions;
  private final ResourceReferenceRepository references;
  private final ConfigReleaseRepository releases;
  private final SchemaValidationService schemaValidation;
  private final AuditService audit;
  private final ObjectMapper mapper;

  public ResourceRegistryService(ResourceDefinitionRepository definitions, ResourceVersionRepository versions,
      ResourceReferenceRepository references, ConfigReleaseRepository releases,
      SchemaValidationService schemaValidation, AuditService audit, ObjectMapper mapper) {
    this.definitions = definitions;
    this.versions = versions;
    this.references = references;
    this.releases = releases;
    this.schemaValidation = schemaValidation;
    this.audit = audit;
    this.mapper = mapper;
  }

  private long tenant() {
    return TenantContext.require();
  }

  public List<ResourceDefinition> list() {
    return definitions.findByTenantIdOrderByResourceKeyAsc(tenant());
  }

  public ResourceDefinition get(long id) {
    return definitions.findByTenantIdAndId(tenant(), id)
        .orElseThrow(() -> new IllegalArgumentException("Resource definition not found"));
  }

  @Transactional
  public ResourceDefinition create(Map<String, Object> body, String actor) {
    String key = requireNamespace(Objects.toString(body.get("resourceKey"), null));
    String kind = Objects.toString(body.get("kind"), "").toLowerCase(Locale.ROOT);
    if (!KINDS.contains(kind)) throw new IllegalArgumentException("Unsupported resource kind: " + kind);
    if (definitions.findByTenantIdAndResourceKey(tenant(), key).isPresent())
      throw new IllegalStateException("Resource key already exists");
    String schema = write(body.getOrDefault("schema", Map.of()));
    var validation = schemaValidation.validateSchema(schema);
    if (!validation.valid()) throw new IllegalArgumentException("Invalid schema: " + String.join("; ", validation.errors()));
    ResourceDefinition definition = new ResourceDefinition();
    definition.setTenantId(tenant());
    definition.setResourceKey(key);
    definition.setKind(kind);
    definition.setScope(Objects.toString(body.get("scope"), "TENANT").toUpperCase(Locale.ROOT));
    definition.setGameId(number(body.get("gameId")));
    definition.setEnvironmentId(number(body.get("environmentId")));
    definition.setSchemaJson(schema);
    definition.setCapabilitiesJson(writeOrNull(body.get("capabilities")));
    definition.setPermissionsJson(writeOrNull(body.get("permissions")));
    definition.setUiJson(writeOrNull(body.get("ui")));
    definition.setStatus(ResourceDefinition.DRAFT);
    definition.setCreatedBy(actor);
    definition.setUpdatedBy(actor);
    ResourceDefinition saved = definitions.save(definition);
    int versionNumber = (int) versions.countByTenantIdAndResourceId(tenant(), saved.getId()) + 1;
    versions.save(version(saved, versionNumber, schema, "initial draft", actor));
    replaceReferences(saved, body.get("references"));
    audit.record(actor, "RESOURCE_CREATED", key, "kind=" + kind + ",version=" + versionNumber);
    return saved;
  }

  @Transactional
  public ResourceDefinition update(long id, Map<String, Object> body, String actor) {
    ResourceDefinition definition = get(id);
    if (ResourceDefinition.RETIRED.equals(definition.getStatus()))
      throw new IllegalStateException("A retired resource definition cannot be edited");
    if (body.containsKey("schema")) {
      String schema = write(body.get("schema"));
      var validation = schemaValidation.validateSchema(schema);
      if (!validation.valid()) throw new IllegalArgumentException("Invalid schema: " + String.join("; ", validation.errors()));
      definition.setSchemaJson(schema);
    }
    if (body.containsKey("capabilities")) definition.setCapabilitiesJson(writeOrNull(body.get("capabilities")));
    if (body.containsKey("permissions")) definition.setPermissionsJson(writeOrNull(body.get("permissions")));
    if (body.containsKey("ui")) definition.setUiJson(writeOrNull(body.get("ui")));
    if (body.containsKey("references")) replaceReferences(definition, body.get("references"));
    definition.setStatus(ResourceDefinition.DRAFT);
    definition.setUpdatedBy(actor);
    definition.setUpdatedAt(Instant.now());
    ResourceDefinition saved = definitions.save(definition);
    int versionNumber = (int) versions.countByTenantIdAndResourceId(tenant(), saved.getId()) + 1;
    versions.save(version(saved, versionNumber, saved.getSchemaJson(),
        Objects.toString(body.get("changeNote"), "draft update"), actor));
    audit.record(actor, "RESOURCE_UPDATED", saved.getResourceKey(), "version=" + versionNumber);
    return saved;
  }

  public List<ResourceVersion> versionHistory(long id) {
    get(id);
    return versions.findByTenantIdAndResourceIdOrderByVersionNumberDesc(tenant(), id);
  }

  /** Dry-run validation report: schema validity plus reference graph completeness. */
  public Map<String, Object> validate(long id) {
    ResourceDefinition definition = get(id);
    var schema = schemaValidation.validateSchema(definition.getSchemaJson());
    List<Map<String, Object>> missing = new ArrayList<>();
    List<Map<String, Object>> present = new ArrayList<>();
    for (ResourceReference reference : references.findByTenantIdAndResourceId(tenant(), id)) {
      Optional<ResourceDefinition> target = definitions.findByTenantIdAndResourceKey(tenant(), reference.getReferenceKey());
      Map<String, Object> row = new LinkedHashMap<>();
      row.put("key", reference.getReferenceKey());
      row.put("kind", reference.getReferenceKind());
      row.put("optional", reference.isOptional());
      if (target.isPresent()) {
        row.put("status", target.get().getStatus());
        present.add(row);
      } else {
        row.put("status", "MISSING");
        missing.add(row);
      }
    }
    boolean valid = schema.valid() && missing.stream().noneMatch(row -> !Boolean.TRUE.equals(row.get("optional")));
    List<String> errors = new ArrayList<>(schema.errors());
    missing.stream().filter(row -> !Boolean.TRUE.equals(row.get("optional")))
        .forEach(row -> errors.add("Missing required reference: " + row.get("key")));
    Map<String, Object> report = new LinkedHashMap<>();
    report.put("valid", valid);
    report.put("errors", errors);
    report.put("references", present);
    report.put("missingReferences", missing);
    report.put("sensitiveFields", schemaValidation.sensitiveFields(definition.getSchemaJson()));
    return report;
  }

  /**
   * Publishes the current draft. A publish that fails validation leaves the ACTIVE version
   * untouched, so rollback is always possible and running instances keep working.
   */
  @Transactional
  public ResourceVersion publish(long id, String changeNote, String actor) {
    ResourceDefinition definition = get(id);
    Map<String, Object> report = validate(id);
    if (!Boolean.TRUE.equals(report.get("valid")))
      throw new IllegalArgumentException("Resource cannot be published: " + report.get("errors"));
    List<ResourceVersion> history = versions.findByTenantIdAndResourceIdOrderByVersionNumberDesc(tenant(), id);
    ResourceVersion draft = history.isEmpty() ? null : history.get(0);
    if (draft == null) throw new IllegalStateException("Resource has no draft to publish");
    if (ResourceDefinition.PUBLISHED.equals(draft.getStatus())) return draft;
    draft.setStatus(ResourceDefinition.PUBLISHED);
    draft.setPublishedBy(actor);
    draft.setPublishedAt(Instant.now());
    if (changeNote != null && !changeNote.isBlank()) draft.setChangeNote(changeNote);
    ResourceVersion published = versions.save(draft);
    definition.setStatus(ResourceDefinition.ACTIVE);
    definition.setActiveVersionId(published.getId());
    definition.setUpdatedBy(actor);
    definition.setUpdatedAt(Instant.now());
    definitions.save(definition);
    audit.record(actor, "RESOURCE_PUBLISHED", definition.getResourceKey(),
        "version=" + published.getVersionNumber() + ",hash=" + published.getContentHash());
    return published;
  }

  /** Rolls back by deriving a new draft from a historical version; history is never rewritten. */
  @Transactional
  public ResourceDefinition rollback(long id, int versionNumber, String actor) {
    ResourceDefinition definition = get(id);
    ResourceVersion target = versions.findByTenantIdAndResourceIdAndVersionNumber(tenant(), id, versionNumber)
        .orElseThrow(() -> new IllegalArgumentException("Resource version not found"));
    int next = (int) versions.countByTenantIdAndResourceId(tenant(), id) + 1;
    versions.save(version(definition, next, target.getSchemaJson(), "rollback to " + versionNumber, actor));
    definition.setSchemaJson(target.getSchemaJson());
    definition.setStatus(ResourceDefinition.DRAFT);
    definition.setUpdatedBy(actor);
    definition.setUpdatedAt(Instant.now());
    ResourceDefinition saved = definitions.save(definition);
    audit.record(actor, "RESOURCE_ROLLBACK_DRAFTED", definition.getResourceKey(), "from=" + versionNumber + ",draft=" + next);
    return saved;
  }

  @Transactional
  public ResourceDefinition retire(long id, String actor) {
    ResourceDefinition definition = get(id);
    definition.setStatus(ResourceDefinition.RETIRED);
    definition.setUpdatedBy(actor);
    definition.setUpdatedAt(Instant.now());
    ResourceDefinition saved = definitions.save(definition);
    audit.record(actor, "RESOURCE_RETIRED", definition.getResourceKey(), "status=RETIRED");
    return saved;
  }

  /** Field-level diff between two versions, used by the review UI before publishing. */
  public Map<String, Object> diff(long id, int from, int to) {
    get(id);
    ResourceVersion left = versions.findByTenantIdAndResourceIdAndVersionNumber(tenant(), id, from)
        .orElseThrow(() -> new IllegalArgumentException("Source version not found"));
    ResourceVersion right = versions.findByTenantIdAndResourceIdAndVersionNumber(tenant(), id, to)
        .orElseThrow(() -> new IllegalArgumentException("Target version not found"));
    List<Map<String, Object>> changes = new ArrayList<>();
    try {
      JsonNode a = mapper.readTree(left.getSchemaJson());
      JsonNode b = mapper.readTree(right.getSchemaJson());
      diffNodes("", a, b, changes);
    } catch (Exception e) {
      throw new IllegalArgumentException("Versions could not be compared");
    }
    Map<String, Object> result = new LinkedHashMap<>();
    result.put("from", from);
    result.put("to", to);
    result.put("fromHash", left.getContentHash());
    result.put("toHash", right.getContentHash());
    result.put("changes", changes);
    return result;
  }

  /** Reference graph for a resource, including where it is referenced from. */
  public Map<String, Object> references(long id) {
    ResourceDefinition definition = get(id);
    Map<String, Object> result = new LinkedHashMap<>();
    result.put("dependsOn", references.findByTenantIdAndResourceId(tenant(), id));
    result.put("referencedBy", references.findByTenantIdAndReferenceKey(tenant(), definition.getResourceKey()));
    return result;
  }

  // ------------------------------------------------------------------ config packages

  public List<ConfigRelease> releases() {
    return releases.findByTenantIdOrderByCreatedAtDesc(tenant());
  }

  /** Exports the tenant's resource definitions as a portable, checksummed manifest. */
  public Map<String, Object> exportPackage(List<Long> ids) {
    List<ResourceDefinition> selected = ids == null || ids.isEmpty()
        ? definitions.findByTenantIdOrderByResourceKeyAsc(tenant())
        : ids.stream().map(this::get).toList();
    List<Map<String, Object>> resources = new ArrayList<>();
    for (ResourceDefinition definition : selected) {
      Map<String, Object> entry = new LinkedHashMap<>();
      entry.put("resourceKey", definition.getResourceKey());
      entry.put("kind", definition.getKind());
      entry.put("scope", definition.getScope());
      entry.put("schema", read(definition.getSchemaJson()));
      entry.put("capabilities", readOrNull(definition.getCapabilitiesJson()));
      entry.put("permissions", readOrNull(definition.getPermissionsJson()));
      entry.put("ui", readOrNull(definition.getUiJson()));
      entry.put("version", definition.getVersion());
      entry.put("references", references.findByTenantIdAndResourceId(tenant(), definition.getId()).stream()
          .map(reference -> Map.of("key", reference.getReferenceKey(), "kind", reference.getReferenceKind(),
              "optional", reference.isOptional()))
          .toList());
      resources.add(entry);
    }
    Map<String, Object> manifest = new LinkedHashMap<>();
    manifest.put("manifestVersion", 1);
    manifest.put("exportedAt", Instant.now().toString());
    manifest.put("resources", resources);
    manifest.put("checksum", checksum(write(manifest)));
    return manifest;
  }

  /** Imports a package and reports a dry-run diff instead of mutating state when requested. */
  @Transactional
  public Map<String, Object> importPackage(Map<String, Object> manifest, boolean dryRun, String actor) {
    Object raw = manifest.get("resources");
    if (!(raw instanceof List<?> list)) throw new IllegalArgumentException("Package manifest has no resources");
    List<Map<String, Object>> plan = new ArrayList<>();
    List<String> conflicts = new ArrayList<>();
    for (Object item : list) {
      if (!(item instanceof Map<?, ?> resource)) throw new IllegalArgumentException("Package resource entry is invalid");
      String key = Objects.toString(resource.get("resourceKey"), null);
      if (key == null) throw new IllegalArgumentException("Package resource is missing resourceKey");
      Optional<ResourceDefinition> existing = definitions.findByTenantIdAndResourceKey(tenant(), key);
      Map<String, Object> action = new LinkedHashMap<>();
      action.put("resourceKey", key);
      action.put("action", existing.isPresent() ? "UPDATE" : "CREATE");
      var schema = schemaValidation.validateSchema(write(resource.get("schema")));
      action.put("schemaValid", schema.valid());
      if (!schema.valid()) conflicts.add(key + ": " + String.join("; ", schema.errors()));
      plan.add(action);
    }
    if (dryRun || !conflicts.isEmpty()) {
      Map<String, Object> report = new LinkedHashMap<>();
      report.put("dryRun", true);
      report.put("valid", conflicts.isEmpty());
      report.put("plan", plan);
      report.put("conflicts", conflicts);
      return report;
    }
    for (Object item : list) {
      @SuppressWarnings("unchecked") Map<String, Object> resource = (Map<String, Object>) item;
      String key = String.valueOf(resource.get("resourceKey"));
      Optional<ResourceDefinition> existing = definitions.findByTenantIdAndResourceKey(tenant(), key);
      if (existing.isPresent()) update(existing.get().getId(), resource, actor);
      else create(resource, actor);
    }
    audit.record(actor, "CONFIG_PACKAGE_IMPORTED", "package", "resources=" + list.size());
    Map<String, Object> report = new LinkedHashMap<>();
    report.put("dryRun", false);
    report.put("valid", true);
    report.put("applied", plan.size());
    return report;
  }

  /** Registers a signed package for approval-gated production rollout. */
  @Transactional
  public ConfigRelease registerRelease(String releaseKey, Map<String, Object> manifest, String signature, String actor) {
    if (releaseKey == null || !releaseKey.matches("[a-z0-9][a-z0-9._-]{0,159}"))
      throw new IllegalArgumentException("releaseKey is invalid");
    if (releases.findByTenantIdAndReleaseKey(tenant(), releaseKey).isPresent())
      throw new IllegalStateException("Release key already exists");
    ConfigRelease release = new ConfigRelease();
    release.setTenantId(tenant());
    release.setReleaseKey(releaseKey);
    release.setManifestJson(write(manifest));
    release.setSignature(signature);
    release.setCreatedBy(actor);
    ConfigRelease saved = releases.save(release);
    audit.record(actor, "CONFIG_RELEASE_REGISTERED", releaseKey, "status=DRAFT");
    return saved;
  }

  private ResourceVersion version(ResourceDefinition definition, int versionNumber, String schema, String note,
      String actor) {
    ResourceVersion version = new ResourceVersion();
    version.setTenantId(tenant());
    version.setResourceId(definition.getId());
    version.setVersionNumber(versionNumber);
    version.setSchemaJson(schema);
    version.setContentHash(checksum(schema));
    version.setChangeNote(note);
    version.setCreatedBy(actor);
    return version;
  }

  private void replaceReferences(ResourceDefinition definition, Object raw) {
    references.deleteByTenantIdAndResourceId(tenant(), definition.getId());
    if (!(raw instanceof List<?> list)) return;
    for (Object item : list) {
      if (!(item instanceof Map<?, ?> row)) continue;
      String key = Objects.toString(row.get("key"), null);
      if (key == null) continue;
      ResourceReference reference = new ResourceReference();
      reference.setTenantId(tenant());
      reference.setResourceId(definition.getId());
      reference.setReferenceKey(key);
      reference.setReferenceKind(Objects.toString(row.get("kind"), "resource"));
      reference.setOptional(Boolean.parseBoolean(String.valueOf(row.get("optional") == null ? false : row.get("optional"))));
      references.save(reference);
    }
  }

  private void diffNodes(String path, JsonNode left, JsonNode right, List<Map<String, Object>> changes) {
    if (left == null) left = mapper.getNodeFactory().nullNode();
    if (right == null) right = mapper.getNodeFactory().nullNode();
    if (left.equals(right)) return;
    if (left.isObject() && right.isObject()) {
      Set<String> names = new TreeSet<>();
      left.fieldNames().forEachRemaining(names::add);
      right.fieldNames().forEachRemaining(names::add);
      for (String name : names) {
        diffNodes(path.isEmpty() ? name : path + "." + name, left.get(name), right.get(name), changes);
      }
      return;
    }
    Map<String, Object> change = new LinkedHashMap<>();
    change.put("path", path);
    change.put("from", left.isMissingNode() ? null : mapper.convertValue(left, Object.class));
    change.put("to", right.isMissingNode() ? null : mapper.convertValue(right, Object.class));
    changes.add(change);
  }

  private String requireNamespace(String value) {
    if (value == null || !value.matches("[a-z0-9][a-z0-9._-]{0,199}"))
      throw new IllegalArgumentException("resourceKey must use lowercase letters, digits, dot, dash or underscore");
    int dot = value.indexOf('.');
    if (dot < 1) throw new IllegalArgumentException("resourceKey must be namespaced, e.g. core.players or game.x.y");
    String namespace = value.substring(0, dot);
    if (!RESERVED_NAMESPACES.contains(namespace))
      throw new IllegalArgumentException("resourceKey namespace must be one of core, game, plugin, tenant");
    return value;
  }

  private Long number(Object value) {
    if (value == null) return null;
    try {
      return Long.parseLong(String.valueOf(value));
    } catch (NumberFormatException e) {
      throw new IllegalArgumentException("Numeric reference is invalid");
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

  private Object readOrNull(String json) {
    if (json == null || json.isBlank()) return null;
    return read(json);
  }

  private Object read(String json) {
    try {
      return mapper.readValue(json, Object.class);
    } catch (Exception e) {
      throw new IllegalArgumentException("Stored payload is not valid JSON");
    }
  }

  private String checksum(String value) {
    try {
      byte[] digest = MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8));
      StringBuilder builder = new StringBuilder();
      for (byte b : digest) builder.append(String.format("%02x", b));
      return builder.toString();
    } catch (Exception e) {
      throw new IllegalStateException(e);
    }
  }
}
