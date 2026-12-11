package com.gmweb.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

import com.gmweb.model.FieldPolicy;
import com.gmweb.repo.DecryptionGrantRepository;
import com.gmweb.repo.FieldPolicyRepository;
import com.gmweb.security.AuthorizationService;
import com.gmweb.security.TenantContext;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Column-rule capture for the legacy export chain. Every row of one artifact must use the rule that
 * was captured before the first row; {@code apply} never re-reads the policy store.
 */
class LegacyExportProjectionTest {
  private final FieldPolicyRepository policies = mock(FieldPolicyRepository.class);
  private final FieldPolicyService fieldPolicies =
      spy(
          new FieldPolicyService(
              policies, mock(DecryptionGrantRepository.class), mock(AuthorizationService.class), event -> {}));
  private final LegacyExportProjection projection = new LegacyExportProjection(policies, fieldPolicies);
  private final Map<String, FieldPolicy> stored = new LinkedHashMap<>();

  @BeforeEach
  void setUp() {
    TenantContext.set(1L);
    when(policies.findByTenantIdAndResourceKindAndFieldName(anyLong(), anyString(), anyString()))
        .thenAnswer(invocation -> Optional.ofNullable(stored.get(invocation.getArgument(2))));
  }

  @AfterEach
  void tearDown() {
    TenantContext.clear();
  }

  @Test
  void planReproducesEveryMaskPatternSemantically() {
    record Case(String pattern, String value, String normalized) {}
    List<Case> cases =
        List.of(
            new Case(null, "abcde", "GENERIC"),
            new Case("", "abcde", "GENERIC"),
            new Case("   ", "abcde", "GENERIC"),
            new Case(" GENERIC ", "abcde", "GENERIC"),
            new Case("generic", "abcde", "GENERIC"),
            new Case("FULL", "abcde", "FULL"),
            new Case("full", "abcde", "FULL"),
            new Case("ACCOUNT", "12345678", "ACCOUNT"),
            new Case("EMAIL", "alice@example.com", "EMAIL"),
            new Case("PHONE", "13800138000", "PHONE"),
            new Case("UNKNOWN", "abcde", "GENERIC"),
            new Case("PHONE ", "13800138000", "GENERIC"));
    for (Case item : cases) {
      stored.clear();
      stored.put("action", policy("action", true, true, item.pattern()));

      ExportProjectionPlan plan = projection.plan("audit-logs", List.of("action"));
      ExportColumnRule rule = plan.rules().get(0);

      assertThat(rule.effect()).as("effect for pattern %s", item.pattern()).isEqualTo(ExportColumnRule.MASKED);
      assertThat(rule.pattern()).as("normalized pattern %s", item.pattern()).isEqualTo(item.normalized());
      assertThat(projection.apply(plan, Map.of("action", item.value())))
          .as("rendered cell for pattern %s", item.pattern())
          .containsEntry("action", fieldPolicies.mask(item.value(), item.pattern()));
    }
  }

  @Test
  void clearRulesKeepValueTypesAndPlanOrder() {
    stored.put("count", policy("count", true, false, null));
    stored.put("name", policy("name", true, false, "FULL"));

    ExportProjectionPlan plan = projection.plan("audit-logs", List.of("count", "name", "action"));
    Map<String, Object> row = new LinkedHashMap<>();
    row.put("action", "x");
    row.put("name", "n");
    row.put("count", 42);
    Map<String, Object> projected = projection.apply(plan, row);

    assertThat(new ArrayList<>(projected.keySet())).containsExactly("count", "name", "action");
    assertThat(projected.get("count")).isInstanceOf(Integer.class).isEqualTo(42);
    assertThat(projected.get("name")).isEqualTo("n");
    assertThat(plan.rules()).extracting(ExportColumnRule::effect).containsOnly(ExportColumnRule.CLEAR);
    assertThat(plan.rules()).extracting(ExportColumnRule::pattern).containsOnlyNulls();
  }

  @Test
  void policyStateDistinguishesAbsentDisabledAndPresent() {
    stored.put("disabled", policy("disabled", false, true, "FULL"));
    stored.put("plain", policy("plain", true, false, null));
    stored.put("secret", policy("secret", true, true, "FULL"));

    ExportProjectionPlan plan =
        projection.plan("audit-logs", List.of("absent", "disabled", "plain", "secret"));

    assertThat(plan.rules())
        .extracting(ExportColumnRule::policyState)
        .containsExactly(
            ExportColumnRule.ABSENT,
            ExportColumnRule.DISABLED,
            ExportColumnRule.PRESENT,
            ExportColumnRule.PRESENT);
    assertThat(plan.rules())
        .extracting(ExportColumnRule::effect)
        .containsExactly(
            ExportColumnRule.CLEAR,
            ExportColumnRule.CLEAR,
            ExportColumnRule.CLEAR,
            ExportColumnRule.MASKED);
  }

  @Test
  void planReadsEachFinalColumnExactlyOnce() {
    stored.put("action", policy("action", true, false, null));
    stored.put("accountId", policy("accountId", true, true, "ACCOUNT"));

    projection.plan("audit-logs", List.of("action", "accountId"));

    verify(policies).findByTenantIdAndResourceKindAndFieldName(1L, "audit-logs", "action");
    verify(policies).findByTenantIdAndResourceKindAndFieldName(1L, "audit-logs", "accountId");
    verifyNoMoreInteractions(policies);
  }

  @Test
  void applyIsPolicyFreeAndLeavesInputUntouched() {
    stored.put("action", policy("action", true, true, "FULL"));
    ExportProjectionPlan plan = projection.plan("audit-logs", List.of("action"));
    clearInvocations(policies, fieldPolicies);

    Map<String, Object> row = new LinkedHashMap<>();
    row.put("action", null);
    Map<String, Object> nullRow = projection.apply(plan, row);
    Map<String, Object> maskedRow = projection.apply(plan, Map.of("action", "kept"));

    assertThat(nullRow).isNotSameAs(row).containsEntry("action", null);
    assertThat(maskedRow).containsEntry("action", "[REDACTED]");
    assertThat(row).containsEntry("action", null);
    verifyNoInteractions(policies);
    verify(fieldPolicies, never()).mask(isNull(), any());
    verify(fieldPolicies, times(1)).mask(eq("kept"), eq("FULL"));
  }

  @Test
  void planIsImmutableAgainstLaterPolicyAndColumnChanges() {
    FieldPolicy policy = policy("action", true, false, null);
    stored.put("action", policy);
    List<String> columns = new ArrayList<>(List.of("action"));

    ExportProjectionPlan plan = projection.plan("audit-logs", columns);
    String sha = plan.planSha256();
    policy.setMasked(true);
    policy.setMaskPattern("FULL");
    stored.clear();
    columns.clear();
    columns.add("other");

    assertThat(plan.rules()).hasSize(1);
    assertThat(plan.rules().get(0).effect()).isEqualTo(ExportColumnRule.CLEAR);
    assertThat(plan.planSha256()).isEqualTo(sha);
    assertThatThrownBy(
            () ->
                plan
                    .rules()
                    .add(
                        new ExportColumnRule(
                            "x", ExportColumnRule.CLEAR, null, ExportColumnRule.ABSENT)))
        .isInstanceOf(UnsupportedOperationException.class);
    assertThat(projection.apply(plan, Map.of("action", "kept"))).containsEntry("action", "kept");
  }

  @Test
  void digestIsStableAndDistinguishesVersionRulesAndOrder() {
    stored.put("action", policy("action", true, false, null));
    stored.put("accountId", policy("accountId", true, true, "ACCOUNT"));
    ExportProjectionPlan plan = projection.plan("audit-logs", List.of("action", "accountId"));

    ExportProjectionPlan again = projection.plan("audit-logs", List.of("action", "accountId"));
    assertThat(again.planSha256()).isEqualTo(plan.planSha256());
    assertThat(again).isEqualTo(plan);

    ExportProjectionPlan reversed = projection.plan("audit-logs", List.of("accountId", "action"));
    assertThat(reversed.planSha256()).isNotEqualTo(plan.planSha256());

    assertThat(ExportProjectionPlan.of(2, plan.rules()).planSha256())
        .isNotEqualTo(plan.planSha256());

    stored.put("accountId", policy("accountId", true, true, "PHONE"));
    assertThat(projection.plan("audit-logs", List.of("action", "accountId")).planSha256())
        .isNotEqualTo(plan.planSha256());
  }

  @Test
  void digestMatchesIndependentlyComputedVectors() {
    ExportProjectionPlan vector =
        ExportProjectionPlan.of(
            1,
            List.of(
                new ExportColumnRule(
                    "action", ExportColumnRule.CLEAR, null, ExportColumnRule.PRESENT),
                new ExportColumnRule(
                    "accountId", ExportColumnRule.MASKED, "ACCOUNT", ExportColumnRule.PRESENT)));
    assertThat(ExportProjectionPlan.canonicalBytes(1, vector.rules())).hasSize(110);
    assertThat(vector.planSha256())
        .isEqualTo("44a06329c3707060669251437329e0776be5bbfd7840f07e57757f0755e85715");

    ExportProjectionPlan separator =
        ExportProjectionPlan.of(
            1,
            List.of(
                new ExportColumnRule(
                    "a|b", ExportColumnRule.CLEAR, null, ExportColumnRule.ABSENT)));
    assertThat(ExportProjectionPlan.canonicalBytes(1, separator.rules())).hasSize(65);
    assertThat(separator.planSha256())
        .isEqualTo("a5e0a48ab2b7754b4594375b2d0dbecf56c8d46edfae7828cfa4ef2d82dc7b05");
  }

  @Test
  void everyRowUsesTheRuleCapturedBeforeTheFirstRow() {
    FieldPolicy policy = policy("action", true, false, null);
    stored.put("action", policy);
    ExportProjectionPlan plan = projection.plan("audit-logs", List.of("action"));

    Map<String, Object> first = projection.apply(plan, Map.of("action", "kept"));
    policy.setMasked(true);
    policy.setMaskPattern("FULL");
    Map<String, Object> second = projection.apply(plan, Map.of("action", "kept"));

    assertThat(second).isEqualTo(first).containsEntry("action", "kept");

    ExportProjectionPlan next = projection.plan("audit-logs", List.of("action"));
    assertThat(next.rules().get(0).effect()).isEqualTo(ExportColumnRule.MASKED);
    assertThat(next.rules().get(0).pattern()).isEqualTo("FULL");
    assertThat(projection.apply(next, Map.of("action", "kept")))
        .containsEntry("action", "[REDACTED]");
  }

  @Test
  void patternChangeAfterCaptureKeepsTheCapturedPattern() {
    FieldPolicy policy = policy("action", true, true, "PHONE");
    stored.put("action", policy);
    ExportProjectionPlan plan = projection.plan("audit-logs", List.of("action"));

    Map<String, Object> first = projection.apply(plan, Map.of("action", "13800138000"));
    policy.setMaskPattern("EMAIL");
    Map<String, Object> second = projection.apply(plan, Map.of("action", "13800138000"));

    assertThat(second).isEqualTo(first).containsEntry("action", "****8000");

    ExportProjectionPlan next = projection.plan("audit-logs", List.of("action"));
    assertThat(next.rules().get(0).pattern()).isEqualTo("EMAIL");
    assertThat(projection.apply(next, Map.of("action", "alice@example.com")))
        .containsEntry("action", "a***@example.com");
  }

  @Test
  void deletingOrDisablingAfterCaptureKeepsTheCapturedEffect() {
    FieldPolicy policy = policy("action", true, true, "FULL");
    stored.put("action", policy);
    ExportProjectionPlan plan = projection.plan("audit-logs", List.of("action"));

    stored.clear();
    assertThat(projection.apply(plan, Map.of("action", "kept")))
        .containsEntry("action", "[REDACTED]");
    ExportProjectionPlan afterDelete = projection.plan("audit-logs", List.of("action"));
    assertThat(afterDelete.rules().get(0).effect()).isEqualTo(ExportColumnRule.CLEAR);
    assertThat(afterDelete.rules().get(0).policyState()).isEqualTo(ExportColumnRule.ABSENT);

    stored.put("action", policy);
    ExportProjectionPlan second = projection.plan("audit-logs", List.of("action"));
    policy.setEnabled(false);
    assertThat(projection.apply(second, Map.of("action", "kept")))
        .containsEntry("action", "[REDACTED]");
    ExportProjectionPlan afterDisable = projection.plan("audit-logs", List.of("action"));
    assertThat(afterDisable.rules().get(0).effect()).isEqualTo(ExportColumnRule.CLEAR);
    assertThat(afterDisable.rules().get(0).policyState()).isEqualTo(ExportColumnRule.DISABLED);
  }

  private FieldPolicy policy(String field, boolean enabled, boolean masked, String pattern) {
    FieldPolicy policy = new FieldPolicy();
    policy.setTenantId(1L);
    policy.setResourceKind("audit-logs");
    policy.setFieldName(field);
    policy.setEnabled(enabled);
    policy.setMasked(masked);
    policy.setMaskPattern(pattern);
    return policy;
  }
}
