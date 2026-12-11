package com.gmweb.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.gmweb.model.Entitlement;
import com.gmweb.model.LicenseKey;
import com.gmweb.model.UsageEvent;
import com.gmweb.repo.EntitlementRepository;
import com.gmweb.repo.LicenseKeyRepository;
import com.gmweb.repo.UsageEventRepository;
import com.gmweb.security.TenantContext;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.*;

/**
 * Plans, entitlements, metering and licensing (roadmap 4.10 / BILL-001).
 *
 * <p>Entitlements gate features, usage events provide the billing and reconciliation
 * ledger, and licenses are signed with HMAC so an air-gapped deployment can verify its
 * license without calling home. A license past its expiry keeps working through its grace
 * window and then fails closed.
 */
@Service
public class BillingService {
  public static final List<String> PLANS = List.of("COMMUNITY", "PROFESSIONAL", "ENTERPRISE");
  private static final Map<String, List<String>> PLAN_FEATURES = Map.of(
      "COMMUNITY", List.of("core.platform", "core.query", "core.operations"),
      "PROFESSIONAL", List.of("core.platform", "core.query", "core.operations", "core.exports", "core.workflow",
          "core.connectors"),
      "ENTERPRISE", List.of("core.platform", "core.query", "core.operations", "core.exports", "core.workflow",
          "core.connectors", "core.sso", "core.scim", "core.mfa", "core.multi-region", "core.audit-export"));

  private final EntitlementRepository entitlements;
  private final UsageEventRepository usage;
  private final LicenseKeyRepository licenses;
  private final AuditService audit;
  private final ObjectMapper mapper;
  private final String signingSecret;

  public BillingService(EntitlementRepository entitlements, UsageEventRepository usage, LicenseKeyRepository licenses,
      AuditService audit, ObjectMapper mapper,
      @Value("${app.platform.licensing.signing-secret:${remote.signing-secret:}}") String signingSecret) {
    this.entitlements = entitlements;
    this.usage = usage;
    this.licenses = licenses;
    this.audit = audit;
    this.mapper = mapper;
    this.signingSecret = signingSecret;
  }

  private long tenant() {
    return TenantContext.require();
  }

  // ------------------------------------------------------------------ entitlements

  public List<Entitlement> entitlements() {
    return entitlements.findByTenantIdOrderByFeatureKeyAsc(tenant());
  }

  public boolean entitled(String featureKey) {
    return entitlements.findByTenantIdAndFeatureKey(tenant(), featureKey)
        .map(entitlement -> entitlement.isActiveAt(Instant.now()))
        .orElse(false);
  }

  /** Fails closed when the tenant's entitlement is absent, disabled or expired. */
  public void require(String featureKey) {
    if (!entitled(featureKey))
      throw new org.springframework.security.access.AccessDeniedException("Feature is not entitled: " + featureKey);
  }

  @Transactional
  public List<Entitlement> applyPlan(String planKey, String actor) {
    String plan = planKey == null ? "COMMUNITY" : planKey.toUpperCase(Locale.ROOT);
    if (!PLANS.contains(plan)) throw new IllegalArgumentException("Unsupported plan: " + planKey);
    List<String> features = PLAN_FEATURES.get(plan);
    for (Entitlement existing : entitlements.findByTenantIdOrderByFeatureKeyAsc(tenant())) {
      boolean shouldBeEnabled = features.contains(existing.getFeatureKey());
      if (existing.getPlanKey().equals(plan) && existing.isEnabled() == shouldBeEnabled) continue;
      existing.setEnabled(shouldBeEnabled);
      existing.setPlanKey(plan);
      entitlements.save(existing);
    }
    for (String feature : features) {
      if (entitlements.findByTenantIdAndFeatureKey(tenant(), feature).isPresent()) continue;
      Entitlement entitlement = new Entitlement();
      entitlement.setTenantId(tenant());
      entitlement.setFeatureKey(feature);
      entitlement.setPlanKey(plan);
      entitlement.setEnabled(true);
      entitlement.setSource("PLAN");
      entitlements.save(entitlement);
    }
    audit.record(actor, "ENTITLEMENTS_APPLIED", plan, "features=" + features.size());
    return entitlements();
  }

  @Transactional
  public Entitlement grantAddOn(String featureKey, Long limit, Instant expiresAt, String actor) {
    if (featureKey == null || featureKey.isBlank()) throw new IllegalArgumentException("featureKey is required");
    Entitlement entitlement = entitlements.findByTenantIdAndFeatureKey(tenant(), featureKey).orElseGet(Entitlement::new);
    entitlement.setTenantId(tenant());
    entitlement.setFeatureKey(featureKey);
    if (entitlement.getPlanKey() == null) entitlement.setPlanKey("COMMUNITY");
    entitlement.setEnabled(true);
    entitlement.setLimitValue(limit);
    entitlement.setExpiresAt(expiresAt);
    entitlement.setSource("ADD_ON");
    Entitlement saved = entitlements.save(entitlement);
    audit.record(actor, "ADD_ON_GRANTED", featureKey, "limit=" + limit);
    return saved;
  }

  // ----------------------------------------------------------------------- metering

  /** Records metered usage. Never fails the caller, so metering cannot break a business action. */
  @Transactional
  public void recordUsage(String usageKey, long quantity, String reference) {
    try {
      UsageEvent event = new UsageEvent();
      event.setTenantId(tenant());
      event.setUsageKey(usageKey);
      event.setQuantity(quantity);
      event.setGameId(TenantContext.gameId());
      event.setEnvironmentId(TenantContext.environmentId());
      event.setReference(reference);
      event.setActor(TenantContext.actor());
      usage.save(event);
    } catch (RuntimeException ignored) {
      // Metering is best-effort; a lost usage row must not fail an operator action.
    }
  }

  public Map<String, Object> usageSummary(int days) {
    Instant from = Instant.now().minus(Duration.ofDays(Math.max(1, Math.min(days, 365))));
    Map<String, Object> summary = new LinkedHashMap<>();
    long tenantId = tenant();
    summary.put("from", from.toString());
    for (Object[] row : usage.summarizeSince(tenantId, from)) {
      summary.put(String.valueOf(row[0]), ((Number) row[1]).longValue());
    }
    return summary;
  }

  /** Reconciliation export: a stable, ordered ledger of billable events. */
  public List<Map<String, Object>> reconciliation(int days) {
    Instant from = Instant.now().minus(Duration.ofDays(Math.max(1, Math.min(days, 365))));
    List<Map<String, Object>> rows = new ArrayList<>();
    for (UsageEvent event : usage.findForBilling(tenant(), from)) {
      Map<String, Object> row = new LinkedHashMap<>();
      row.put("recordedAt", event.getRecordedAt().toString());
      row.put("usageKey", event.getUsageKey());
      row.put("quantity", event.getQuantity());
      row.put("gameId", event.getGameId());
      row.put("environmentId", event.getEnvironmentId());
      row.put("reference", event.getReference());
      row.put("actor", event.getActor());
      rows.add(row);
    }
    return rows;
  }

  // ---------------------------------------------------------------------- licensing

  public List<LicenseKey> licenseList() {
    return licenses.findByTenantIdOrderByIssuedAtDesc(tenant());
  }

  @Transactional
  public LicenseKey issueLicense(String planKey, String edition, int seats, int validDays, String actor) {
    String plan = planKey == null ? "COMMUNITY" : planKey.toUpperCase(Locale.ROOT);
    if (!PLANS.contains(plan)) throw new IllegalArgumentException("Unsupported plan: " + planKey);
    if (seats < 0) throw new IllegalArgumentException("seats cannot be negative");
    if (validDays < 1) throw new IllegalArgumentException("validDays must be positive");
    LicenseKey license = new LicenseKey();
    license.setTenantId(tenant());
    license.setLicenseKey("GMWEB-" + UUID.randomUUID().toString().toUpperCase(Locale.ROOT));
    license.setPlanKey(plan);
    license.setEdition(edition);
    license.setSeats(seats);
    license.setExpiresAt(Instant.now().plus(Duration.ofDays(validDays)));
    String payload = write(Map.of("licenseKey", license.getLicenseKey(), "tenantId", license.getTenantId(),
        "planKey", license.getPlanKey(), "edition", Objects.toString(license.getEdition(), ""), "seats", seats,
        "expiresAt", license.getExpiresAt().toString()));
    license.setLicenseJson(payload);
    license.setSignature(sign(payload));
    LicenseKey saved = licenses.save(license);
    audit.record(actor, "LICENSE_ISSUED", saved.getLicenseKey(), "plan=" + plan + ",seats=" + seats);
    return saved;
  }

  /** Verifies a license offline: signature first, then expiry and grace window. */
  public Map<String, Object> verifyLicense(String licenseKey) {
    LicenseKey license = licenses.findByLicenseKey(licenseKey)
        .orElseThrow(() -> new IllegalArgumentException("License was not found"));
    boolean signatureValid = sign(license.getLicenseJson()).equals(license.getSignature());
    Instant now = Instant.now();
    Map<String, Object> result = new LinkedHashMap<>();
    result.put("licenseKey", license.getLicenseKey());
    result.put("signatureValid", signatureValid);
    result.put("revoked", license.getRevokedAt() != null);
    result.put("planKey", license.getPlanKey());
    result.put("seats", license.getSeats());
    result.put("expiresAt", license.getExpiresAt().toString());
    result.put("inGrace", license.isInGrace(now));
    result.put("usable", signatureValid && license.isUsableAt(now));
    return result;
  }

  @Transactional
  public LicenseKey revokeLicense(long id, String actor) {
    LicenseKey license = licenses.findByTenantIdAndId(tenant(), id)
        .orElseThrow(() -> new IllegalArgumentException("License was not found"));
    license.setStatus("REVOKED");
    license.setRevokedAt(Instant.now());
    LicenseKey saved = licenses.save(license);
    audit.record(actor, "LICENSE_REVOKED", license.getLicenseKey(), "revoked=true");
    return saved;
  }

  private String sign(String payload) {
    if (signingSecret == null || signingSecret.isBlank())
      throw new IllegalStateException("License signing secret is not configured");
    try {
      Mac mac = Mac.getInstance("HmacSHA256");
      mac.init(new SecretKeySpec(signingSecret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
      return Base64.getEncoder().encodeToString(mac.doFinal(payload.getBytes(StandardCharsets.UTF_8)));
    } catch (Exception e) {
      throw new IllegalStateException("License could not be signed", e);
    }
  }

  private String write(Object value) {
    try {
      return mapper.writeValueAsString(value);
    } catch (Exception e) {
      throw new IllegalStateException("License payload is not serializable", e);
    }
  }
}
