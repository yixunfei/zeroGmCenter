package com.gmweb.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

import com.gmweb.model.DecryptionGrant;
import com.gmweb.model.FieldPolicy;
import com.gmweb.repo.DecryptionGrantRepository;
import com.gmweb.repo.FieldPolicyRepository;
import com.gmweb.security.AuthorizationService;
import com.gmweb.security.TenantContext;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;

class FieldPolicyPreviewDecisionTest {
  private final FieldPolicyRepository policies = mock(FieldPolicyRepository.class);
  private final DecryptionGrantRepository grants = mock(DecryptionGrantRepository.class);
  private final AuthorizationService authorization = mock(AuthorizationService.class);
  private final FieldPolicyService service = new FieldPolicyService(policies, grants, authorization, event -> {});
  private final UsernamePasswordAuthenticationToken reader = new UsernamePasswordAuthenticationToken("reader", "", List.of());

  @BeforeEach void setIdentity() {
    TenantContext.set(7L);
    TenantContext.setActor("reader");
    SecurityContextHolder.getContext().setAuthentication(reader);
  }

  @AfterEach void clearIdentity() {
    TenantContext.clear();
    SecurityContextHolder.clearContext();
  }

  @Test void oneLookupPreservesSeparatePermissionsAndAnExpiredGrant() {
    var policy = new FieldPolicy();
    policy.setId(9L);
    policy.setFieldName("Name");
    policy.setMasked(true);
    policy.setMaskPattern("FULL");
    policy.setViewPermission("field:view");
    policy.setSearchPermission("field:search");
    when(policies.findByTenantIdAndResourceKindAndFieldName(7L, "dataset:42", "name")).thenReturn(Optional.of(policy));
    when(authorization.has(reader, "field:view")).thenReturn(true);
    var expired = new DecryptionGrant();
    expired.setFieldPolicyId(9L);
    expired.setStatus("APPROVED");
    expired.setExpiresAt(Instant.EPOCH);
    when(grants.findByTenantIdAndResourceKindAndGrantedToAndStatus(7L, "dataset:42", "reader", "APPROVED"))
        .thenReturn(List.of(expired));

    var decisions = service.decideViewAndSearch("dataset:42", Set.of("name")).get("name");

    assertThat(decisions.view()).isEqualTo(new FieldPolicyService.Decision(true, true, "FULL", "Policy INTERNAL"));
    assertThat(decisions.search()).isEqualTo(new FieldPolicyService.Decision(false, false, null, "Missing permission field:search"));
    verify(policies).findByTenantIdAndResourceKindAndFieldName(7L, "dataset:42", "name");
    verifyNoMoreInteractions(policies);
    verify(authorization).has(reader, "field:search");
  }

  @Test void fieldsWithoutEnabledPoliciesShareOneLookupWithinTheTenantAndResource() {
    var fields = Set.of("id", "name", "region");
    when(policies.findByTenantIdAndResourceKindAndFieldNameInAndEnabledTrue(7L, "dataset:42", fields))
        .thenReturn(List.of());

    var decisions = service.decideViewAndSearch("dataset:42", fields);

    assertThat(decisions.keySet()).containsExactlyInAnyOrderElementsOf(fields);
    var allowed = new FieldPolicyService.Decision(true, false, null, null);
    assertThat(decisions.values()).allMatch(pair -> pair.view().equals(allowed) && pair.search().equals(allowed));
    verify(policies).findByTenantIdAndResourceKindAndFieldNameInAndEnabledTrue(7L, "dataset:42", fields);
    verifyNoMoreInteractions(policies);
  }

  @Test void projectingMultipleFieldsWithoutPoliciesUsesOneRepositoryQuery() {
    var fields = Set.of("id", "name", "region");
    when(policies.findByTenantIdAndResourceKindAndFieldNameInAndEnabledTrue(7L, "dataset:42", fields))
        .thenReturn(List.of());

    var projection = service.decideViews("dataset:42", fields);

    assertThat(projection.keySet()).containsExactlyInAnyOrderElementsOf(fields);
    assertThat(projection.values()).containsOnly(new FieldPolicyService.Decision(true, false, null, null));
    verify(policies).findByTenantIdAndResourceKindAndFieldNameInAndEnabledTrue(7L, "dataset:42", fields);
    verifyNoMoreInteractions(policies);
  }

  @Test void projectionUsesDatabaseEqualityAndEvaluatesOnlyViewPermissions() {
    var fields = Set.of("name", "email");
    var name = new FieldPolicy();
    name.setId(9L);
    name.setFieldName("NÁME");
    name.setMasked(true);
    name.setMaskPattern("FULL");
    name.setViewPermission("name:view");
    name.setSearchPermission("name:search");
    var email = new FieldPolicy();
    email.setFieldName("email");
    email.setViewPermission("email:view");
    when(policies.findByTenantIdAndResourceKindAndFieldNameInAndEnabledTrue(7L, "dataset:42", fields))
        .thenReturn(List.of(name, email));
    when(policies.findByTenantIdAndResourceKindAndFieldName(7L, "dataset:42", "name")).thenReturn(Optional.of(name));
    when(authorization.has(reader, "name:view")).thenReturn(true);

    var projection = service.decideViews("dataset:42", fields);

    assertThat(projection.get("name")).isEqualTo(new FieldPolicyService.Decision(true, true, "FULL", "Policy INTERNAL"));
    assertThat(projection.get("email").allowed()).isFalse();
    verify(policies).findByTenantIdAndResourceKindAndFieldName(7L, "dataset:42", "name");
    verify(policies, never()).findByTenantIdAndResourceKindAndFieldName(7L, "dataset:42", "email");
    verify(authorization, never()).has(reader, "name:search");
  }

  @Test void sharedLookupStillUsesDatabaseEqualityForAFieldSpelledDifferently() {
    var fields = Set.of("Name", "name", "region");
    var policy = new FieldPolicy();
    policy.setId(9L);
    policy.setFieldName("Name");
    policy.setMasked(true);
    policy.setMaskPattern("FULL");
    policy.setSearchPermission("field:search");
    when(policies.findByTenantIdAndResourceKindAndFieldNameInAndEnabledTrue(7L, "dataset:42", fields))
        .thenReturn(List.of(policy));
    when(policies.findByTenantIdAndResourceKindAndFieldName(7L, "dataset:42", "name"))
        .thenReturn(Optional.of(policy));
    var disabled = new FieldPolicy();
    disabled.setFieldName("region");
    disabled.setSearchPermission("field:search");
    disabled.setEnabled(false);
    when(policies.findByTenantIdAndResourceKindAndFieldName(7L, "dataset:42", "region"))
        .thenReturn(Optional.of(disabled));

    var decisions = service.decideViewAndSearch("dataset:42", fields);

    assertThat(decisions.get("name")).isEqualTo(decisions.get("Name"));
    assertThat(decisions.get("name").view().masked()).isTrue();
    assertThat(decisions.get("name").search().allowed()).isFalse();
    assertThat(decisions.get("region").search().allowed()).isTrue();
    verify(policies, never()).findByTenantIdAndResourceKindAndFieldName(7L, "dataset:42", "Name");
    verify(policies).findByTenantIdAndResourceKindAndFieldName(7L, "dataset:42", "name");
  }
}
