package com.gmweb.repo;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

import com.gmweb.model.FieldPolicy;
import com.gmweb.model.Tenant;
import java.time.Instant;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentMatchers;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.SpyBean;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.core.namedparam.SqlParameterSource;
import org.springframework.test.context.transaction.TestTransaction;
import org.springframework.transaction.annotation.Transactional;

@SpringBootTest(properties = {
    "spring.datasource.url=jdbc:h2:mem:field-policy-repository;MODE=MySQL;DB_CLOSE_DELAY=-1",
    "spring.datasource.username=sa",
    "spring.datasource.password=",
    "spring.jpa.hibernate.ddl-auto=none",
    "app.data-platform.worker.enabled=false",
    "app.scheduler.enabled=false",
    "spring.task.scheduling.enabled=false"
})
@Transactional
class FieldPolicyRepositoryTest {
  @Autowired FieldPolicyRepository policies;
  @Autowired TenantRepository tenants;
  @SpyBean NamedParameterJdbcTemplate jdbc;

  @Test void selectsOnlyAnEnabledPolicyForTheGivenTenantResourceAndFieldSet() {
    long tenant = tenant("field-policy-primary");
    long otherTenant = tenant("field-policy-other");
    long matchingId = policy(tenant, "dataset:42", "name", true);
    policy(tenant, "dataset:42", "disabled", false);
    policy(tenant, "dataset:43", "other-resource", true);
    policy(otherTenant, "dataset:42", "other-tenant", true);

    assertThat(policies.findEnabledPolicyId(tenant, "dataset:42", Set.of("disabled", "missing", "name")))
        .contains(matchingId);
    assertThat(policies.findEnabledPolicyId(tenant, "dataset:42", Set.of("disabled", "other-resource", "other-tenant")))
        .isEmpty();
    assertThat(policies.findEnabledPolicyId(tenant, "dataset:42", Set.of("NAME"))).isEmpty();
  }

  @Test void loadsEnabledRowsForExactlyTheRequestedTenantResourceAndFields() {
    long tenant = tenant("field-policy-batch");
    long otherTenant = tenant("field-policy-batch-other");
    long name = policy(tenant, "dataset:42", "name", true);
    long balance = policy(tenant, "dataset:42", "balance", true);
    policy(tenant, "dataset:42", "disabled", false);
    policy(tenant, "dataset:42", "unrequested", true);
    policy(tenant, "dataset:43", "name", true);
    policy(otherTenant, "dataset:42", "balance", true);

    assertThat(policies.findByTenantIdAndResourceKindAndFieldNameInAndEnabledTrue(
        tenant, "dataset:42", Set.of("name", "balance", "disabled", "unknown")))
        .extracting(FieldPolicy::getId).containsExactlyInAnyOrder(name, balance);
  }

  @Test void selectsFreshCommittedPoliciesOutsideTheJpaTransaction() {
    long tenant = tenant("field-policy-committed");
    long otherTenant = tenant("field-policy-committed-other");
    long matchingId = policy(tenant, "dataset:42", "name", true);
    policy(tenant, "dataset:42", "disabled", false);
    policy(tenant, "dataset:43", "other-resource", true);
    policy(otherTenant, "dataset:42", "other-tenant", true);
    TestTransaction.flagForCommit();
    TestTransaction.end();

    assertThat(policies.findEnabledPolicyId(tenant, "dataset:42", Set.of())).isEmpty();
    assertThat(policies.findEnabledPolicyId(tenant, "dataset:42", Set.of("name", "disabled"))).contains(matchingId);
    assertThat(policies.findEnabledPolicyId(tenant, "dataset:42", Set.of("NAME", "disabled", "other-resource", "other-tenant")))
        .isEmpty();

    var rule = policies.findById(matchingId).orElseThrow();
    rule.setEnabled(false);
    policies.save(rule);
    assertThat(policies.findEnabledPolicyId(tenant, "dataset:42", Set.of("name"))).isEmpty();
    verify(jdbc, times(3)).queryForList(contains("SELECT id FROM field_policies"), any(SqlParameterSource.class),
        eq(Long.class));
  }

  @Test void retainsJpaFlushBehaviorBeforeCheckingAChangedPolicy() {
    long tenant = tenant("field-policy-pending");
    long matchingId = policy(tenant, "dataset:42", "name", true);
    var rule = policies.findById(matchingId).orElseThrow();
    assertThat(policies.findByTenantIdAndResourceKindAndFieldNameInAndEnabledTrue(
        tenant, "dataset:42", Set.of("name"))).hasSize(1).first().isSameAs(rule);
    rule.setEnabled(false);
    assertThat(policies.findEnabledPolicyId(tenant, "dataset:42", Set.of("name"))).isEmpty();

    rule.setEnabled(true);
    assertThat(policies.findByTenantIdAndResourceKindAndFieldNameInAndEnabledTrue(
        tenant, "dataset:42", Set.of("name"))).hasSize(1).first().isSameAs(rule);
    rule.setEnabled(false);
    assertThat(policies.findByTenantIdAndResourceKindAndFieldNameInAndEnabledTrue(
        tenant, "dataset:42", Set.of("name"))).isEmpty();
  }

  @Test void batchJdbcLookupMatchesPersistedPolicyValuesOutsideTheJpaTransaction() {
    long tenant = tenant("field-policy-jdbc-batch");
    long unrelated = tenant("field-policy-jdbc-batch-other");
    long id = policy(tenant, "dataset:42", "name", true);
    var stored = policies.findById(id).orElseThrow();
    stored.setClassification(FieldPolicy.PII);
    stored.setMasked(true);
    stored.setMaskPattern("FULL");
    stored.setViewPermission("field:view");
    stored.setEditPermission("field:edit");
    stored.setSearchPermission("field:search");
    stored.setCreatedAt(Instant.parse("2026-04-02T12:30:43Z"));
    policy(tenant, "dataset:42", "disabled", false);
    policy(unrelated, "dataset:42", "other-tenant", true);
    policy(tenant, "dataset:43", "other-resource", true);
    TestTransaction.flagForCommit();
    TestTransaction.end();

    assertThat(policies.findByTenantIdAndResourceKindAndFieldNameInAndEnabledTrue(
        tenant, "dataset:42", Set.of())).isEmpty();
    var same = policies.findById(id).orElseThrow();
    assertThat(policies.findByTenantIdAndResourceKindAndFieldNameInAndEnabledTrue(
        tenant, "dataset:42", Set.of("name", "disabled", "other-tenant", "other-resource")))
        .singleElement().usingRecursiveComparison().isEqualTo(same);
    verify(jdbc).query(contains("SELECT * FROM field_policies"), any(SqlParameterSource.class),
        ArgumentMatchers.<RowMapper<FieldPolicy>>any());

    same.setEnabled(false);
    policies.save(same);
    assertThat(policies.findByTenantIdAndResourceKindAndFieldNameInAndEnabledTrue(
        tenant, "dataset:42", Set.of("name"))).isEmpty();
  }

  private long tenant(String key) {
    var tenant = new Tenant();
    tenant.setTenantKey(key);
    tenant.setName(key);
    return tenants.saveAndFlush(tenant).getId();
  }

  private long policy(long tenant, String resource, String field, boolean enabled) {
    var policy = new FieldPolicy();
    policy.setTenantId(tenant);
    policy.setResourceKind(resource);
    policy.setFieldName(field);
    policy.setEnabled(enabled);
    return policies.saveAndFlush(policy).getId();
  }
}
