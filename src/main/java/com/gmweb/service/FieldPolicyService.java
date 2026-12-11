package com.gmweb.service;

import com.gmweb.model.DecryptionGrant;
import com.gmweb.model.FieldPolicy;
import com.gmweb.repo.DecryptionGrantRepository;
import com.gmweb.repo.FieldPolicyRepository;
import com.gmweb.routing.cache.PreviewCacheDependenciesChanged;
import com.gmweb.security.AuthorizationService;
import com.gmweb.security.TenantContext;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.*;
import java.util.function.Function;
import java.util.function.UnaryOperator;

/**
 * Field-level classification, permissions, masking and approved unmasking (roadmap 4.8).
 *
 * <p>View, edit, search and export are decided separately, and a policy with no view
 * permission removes the field entirely instead of returning it masked. Masking is applied
 * at the service boundary so no controller can forget it.
 */
@Service
public class FieldPolicyService {
  public enum Action { VIEW, EDIT, SEARCH, EXPORT }

  public record Decision(boolean allowed, boolean masked, String maskPattern, String reason) {}
  public record ViewSearchDecisions(Decision view, Decision search) {}

  private final FieldPolicyRepository policies;
  private final DecryptionGrantRepository grants;
  private final AuthorizationService authorization;
  private final ApplicationEventPublisher events;

  public FieldPolicyService(FieldPolicyRepository policies, DecryptionGrantRepository grants,
      AuthorizationService authorization, ApplicationEventPublisher events) {
    this.policies = policies;
    this.grants = grants;
    this.authorization = authorization;
    this.events = events;
  }

  private long tenant() {
    return TenantContext.require();
  }

  public List<FieldPolicy> policies(String resourceKind) {
    return resourceKind == null || resourceKind.isBlank()
        ? policies.findByTenantIdOrderByResourceKindAscFieldNameAsc(tenant())
        : policies.findByTenantIdAndResourceKindAndEnabledTrue(tenant(), resourceKind);
  }

  @Transactional
  public FieldPolicy save(Map<String, Object> body, String actor) {
    String kind = require(body.get("resourceKind"), "resourceKind", 60);
    String field = require(body.get("fieldName"), "fieldName", 120);
    FieldPolicy policy = policies.findByTenantIdAndResourceKindAndFieldName(tenant(), kind, field)
        .orElseGet(FieldPolicy::new);
    policy.setTenantId(tenant());
    policy.setResourceKind(kind);
    policy.setFieldName(field);
    if (body.containsKey("classification")) {
      String classification = require(body.get("classification"), "classification", 30).toUpperCase(Locale.ROOT);
      if (!Set.of(FieldPolicy.PUBLIC, FieldPolicy.INTERNAL, FieldPolicy.PII, FieldPolicy.FINANCIAL, FieldPolicy.SECRET)
          .contains(classification))
        throw new IllegalArgumentException("Unsupported classification");
      policy.setClassification(classification);
    }
    policy.setMasked(Boolean.parseBoolean(String.valueOf(body.getOrDefault("masked", policy.isMasked()))));
    if (body.containsKey("maskPattern")) policy.setMaskPattern(optional(body.get("maskPattern"), 60));
    if (body.containsKey("viewPermission")) policy.setViewPermission(optional(body.get("viewPermission"), 180));
    if (body.containsKey("editPermission")) policy.setEditPermission(optional(body.get("editPermission"), 180));
    if (body.containsKey("searchPermission")) policy.setSearchPermission(optional(body.get("searchPermission"), 180));
    if (body.containsKey("exportPermission")) policy.setExportPermission(optional(body.get("exportPermission"), 180));
    if (body.containsKey("enabled")) policy.setEnabled(Boolean.parseBoolean(String.valueOf(body.get("enabled"))));
    // Sensitive classifications are masked by default; an operator must opt out explicitly.
    if (!body.containsKey("masked") && Set.of(FieldPolicy.PII, FieldPolicy.FINANCIAL, FieldPolicy.SECRET)
        .contains(policy.getClassification())) policy.setMasked(true);
    FieldPolicy saved = policies.save(policy);
    events.publishEvent(new PreviewCacheDependenciesChanged(saved.getTenantId()));
    return saved;
  }

  /**
   * Decides one field for the current caller. A masking grant lifts the mask for the
   * requesting user on that resource, and the access itself is audited by the caller.
   */
  public Decision decide(String resourceKind, String field, Action action) {
    return decide(resourceKind, field, action, false, null);
  }

  /** Whether any of these fields has an enabled policy in the current tenant and resource. */
  public boolean hasEnabledPolicy(String resourceKind, Set<String> fields) {
    return !fields.isEmpty()
        && policies.findEnabledPolicyId(tenant(), resourceKind, fields).isPresent();
  }

  /** Samples the current field policies and applies each action's own permission check. */
  public Map<String, ViewSearchDecisions> decideViewAndSearch(String resourceKind, Set<String> fields) {
    return decideFields(resourceKind, fields, found -> new ViewSearchDecisions(
        decide(found, resourceKind, Action.VIEW, false, null),
        decide(found, resourceKind, Action.SEARCH, false, null)));
  }

  /** Samples the current VIEW decisions used together for the result columns and rows. */
  public Map<String, Decision> decideViews(String resourceKind, Set<String> fields) {
    return decideFields(resourceKind, fields, found -> decide(found, resourceKind, Action.VIEW, false, null));
  }

  private <T> Map<String, T> decideFields(String resourceKind, Set<String> fields,
      Function<Optional<FieldPolicy>, T> decideMatched) {
    if (fields.isEmpty()) return Map.of();
    long tenantId = tenant();
    if (fields.size() == 1) {
      String field = fields.iterator().next();
      return Map.of(field, decideMatched.apply(policies.findByTenantIdAndResourceKindAndFieldName(tenantId, resourceKind, field)));
    }

    Map<String, FieldPolicy> enabledByName = new HashMap<>();
    for (FieldPolicy policy : policies.findByTenantIdAndResourceKindAndFieldNameInAndEnabledTrue(
        tenantId, resourceKind, fields)) {
      enabledByName.put(policy.getFieldName(), policy);
    }
    Map<String, T> decisions = new LinkedHashMap<>();
    for (String field : fields) {
      var found = Optional.ofNullable(enabledByName.get(field));
      // A returned spelling may match this field only under the database's collation.
      if (found.isEmpty() && !enabledByName.isEmpty()) {
        found = policies.findByTenantIdAndResourceKindAndFieldName(tenantId, resourceKind, field);
      }
      decisions.put(field, decideMatched.apply(found));
    }
    return decisions;
  }

  private Decision decide(String resourceKind, String field, Action action, boolean tenantDirectory, String defaultMask) {
    return decide(policies.findByTenantIdAndResourceKindAndFieldName(tenant(), resourceKind, field),
        resourceKind, action, tenantDirectory, defaultMask);
  }

  private Decision decide(Optional<FieldPolicy> found, String resourceKind, Action action,
      boolean tenantDirectory, String defaultMask) {
    if (found.isEmpty()) return new Decision(true, defaultMask != null, defaultMask, null);
    FieldPolicy policy = found.get();
    if (!policy.isEnabled()) return new Decision(true, false, null, null);
    String permission = switch (action) {
      case VIEW -> policy.getViewPermission();
      case EDIT -> policy.getEditPermission();
      case SEARCH -> policy.getSearchPermission();
      case EXPORT -> policy.getExportPermission();
    };
    Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
    if (permission != null && !permission.isBlank() && !(tenantDirectory
        ? authorization.hasTenantPermission(authentication, permission) : authorization.has(authentication, permission)))
      return new Decision(false, false, null, "Missing permission " + permission);
    boolean masked = policy.isMasked() && (tenantDirectory || !hasActiveGrant(resourceKind, policy));
    return new Decision(true, masked, policy.getMaskPattern(), masked ? "Policy " + policy.getClassification() : null);
  }

  /** Applies masking to a value according to the policy pattern. */
  public String mask(String value, String pattern) {
    if (value == null) return null;
    String kind = pattern == null ? "GENERIC" : pattern.toUpperCase(Locale.ROOT);
    return switch (kind) {
      case "ACCOUNT" -> value.length() <= 4 ? "*".repeat(value.length())
          : value.substring(0, 2) + "*".repeat(Math.max(1, value.length() - 4)) + value.substring(value.length() - 2);
      case "EMAIL" -> {
        int at = value.indexOf('@');
        yield at <= 1 ? "***" : value.charAt(0) + "***" + value.substring(at);
      }
      case "PHONE" -> value.length() <= 4 ? "****" : "****" + value.substring(value.length() - 4);
      case "FULL" -> "[REDACTED]";
      default -> value.length() <= 2 ? "**" : value.charAt(0) + "*".repeat(value.length() - 2)
          + value.charAt(value.length() - 1);
    };
  }

  /** Projects a row according to the view policies for its resource kind. */
  public Map<String, Object> maskRow(String resourceKind, Map<String, Object> row) {
    return maskRow(row, field -> decide(resourceKind, field, Action.VIEW));
  }

  /** Captures the view policies for a directory response. Grant-based disclosure requires a separate audited read. */
  UnaryOperator<Map<String, Object>> directoryProjection(String resourceKind, List<String> fields,
      Map<String, String> defaultMasks) {
    return directoryView(resourceKind, fields, defaultMasks);
  }

  DirectoryView directoryView(String resourceKind, List<String> fields, Map<String, String> defaultMasks) {
    Map<String, Decision> rules = new HashMap<>();
    for (String field : fields) rules.put(field, decide(resourceKind, field, Action.VIEW, true, defaultMasks.get(field)));
    return new DirectoryView(rules);
  }

  final class DirectoryView implements UnaryOperator<Map<String, Object>> {
    private final Map<String, Decision> rules;

    private DirectoryView(Map<String, Decision> rules) {
      this.rules = Map.copyOf(rules);
    }

    boolean permitsUnmaskedValues() {
      return rules.values().stream().allMatch(rule -> rule.allowed() && !rule.masked());
    }

    @Override public Map<String, Object> apply(Map<String, Object> row) {
      return maskRow(row, rules::get);
    }
  }

  boolean directorySearchable(String resourceKind, String field) {
    return decide(resourceKind, field, Action.SEARCH, true, null).allowed();
  }

  private Map<String, Object> maskRow(Map<String, Object> row, Function<String, Decision> view) {
    Map<String, Object> result = new LinkedHashMap<>();
    for (Map.Entry<String, Object> entry : row.entrySet()) {
      Decision decision = view.apply(entry.getKey());
      if (decision == null || !decision.allowed()) continue;
      Object value = entry.getValue();
      if (decision.masked() && value != null) value = mask(String.valueOf(value), decision.maskPattern());
      result.put(entry.getKey(), value);
    }
    return result;
  }

  /** Fields the caller may search or filter on; used to reject unpermitted predicates. */
  public Set<String> searchableFields(String resourceKind, Collection<String> candidates) {
    Set<String> allowed = new LinkedHashSet<>();
    for (String candidate : candidates) {
      if (decide(resourceKind, candidate, Action.SEARCH).allowed()) allowed.add(candidate);
    }
    return allowed;
  }

  public Set<String> exportableFields(String resourceKind, Collection<String> candidates) {
    Set<String> allowed = new LinkedHashSet<>();
    for (String candidate : candidates) {
      if (decide(resourceKind, candidate, Action.EXPORT).allowed()) allowed.add(candidate);
    }
    return allowed;
  }

  @Transactional
  public DecryptionGrant requestGrant(String resourceKind, String resourceId, String fieldName, String reason,
      String actor) {
    if (reason == null || reason.isBlank()) throw new IllegalArgumentException("A reason is required to unmask a field");
    FieldPolicy policy = policies.findByTenantIdAndResourceKindAndFieldName(tenant(), resourceKind, fieldName)
        .orElseThrow(() -> new IllegalArgumentException("Field policy does not exist"));
    DecryptionGrant grant = new DecryptionGrant();
    grant.setTenantId(tenant());
    grant.setFieldPolicyId(policy.getId());
    grant.setResourceKind(resourceKind);
    grant.setResourceId(resourceId);
    grant.setReason(reason.length() > 500 ? reason.substring(0, 500) : reason);
    grant.setGrantedTo(actor);
    grant.setStatus("PENDING");
    return grants.save(grant);
  }

  @Transactional
  public DecryptionGrant decideGrant(long id, boolean approve, String actor) {
    DecryptionGrant grant = grants.findByTenantIdAndId(tenant(), id)
        .orElseThrow(() -> new IllegalArgumentException("Decryption grant not found"));
    if (!"PENDING".equals(grant.getStatus())) return grant;
    if (approve && actor.equals(grant.getGrantedTo()))
      throw new IllegalArgumentException("A decryption grant cannot be self-approved");
    grant.setStatus(approve ? "APPROVED" : "REJECTED");
    grant.setApprovedBy(actor);
    if (approve) grant.setExpiresAt(Instant.now().plusSeconds(3600));
    DecryptionGrant saved = grants.save(grant);
    if (approve) events.publishEvent(new PreviewCacheDependenciesChanged(saved.getTenantId()));
    return saved;
  }

  public List<DecryptionGrant> grants() {
    return grants.findByTenantIdOrderByCreatedAtDesc(tenant());
  }

  private boolean hasActiveGrant(String resourceKind, FieldPolicy policy) {
    String actor = TenantContext.actor();
    if (actor == null) return false;
    return grants.findByTenantIdAndResourceKindAndGrantedToAndStatus(tenant(), resourceKind, actor, "APPROVED")
        .stream().anyMatch(grant -> grant.getFieldPolicyId().equals(policy.getId()) && grant.isUsableAt(Instant.now()));
  }

  private String require(Object value, String field, int max) {
    String text = optional(value, max);
    if (text == null) throw new IllegalArgumentException(field + " is required");
    return text;
  }

  private String optional(Object value, int max) {
    if (value == null) return null;
    String text = String.valueOf(value).trim();
    if (text.isEmpty()) return null;
    if (text.length() > max) throw new IllegalArgumentException("Field exceeds " + max + " characters");
    return text;
  }
}
