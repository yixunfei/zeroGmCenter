package com.gmweb.repo;

import com.gmweb.model.FieldPolicy;
import jakarta.persistence.EntityManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import org.hibernate.engine.spi.SessionFactoryImplementor;
import org.hibernate.metamodel.mapping.BasicValuedModelPart;
import org.hibernate.type.descriptor.ValueExtractor;
import org.hibernate.type.descriptor.WrapperOptions;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcOperations;
import org.springframework.transaction.support.TransactionSynchronizationManager;

class FieldPolicyLookupImpl implements FieldPolicyLookup {
  private static final String ENABLED_MATCH = """
      WHERE tenant_id = :tenantId AND resource_kind = :resourceKind
        AND field_name IN (:fieldNames) AND enabled
      """;
  private static final String FIND_ENABLED = "SELECT id FROM field_policies\n" + ENABLED_MATCH + "LIMIT 1";
  private static final String FIND_POLICIES = "SELECT * FROM field_policies\n" + ENABLED_MATCH;

  private final NamedParameterJdbcOperations jdbc;
  private final EntityManager entityManager;
  private final ValueExtractor<?> createdAtExtractor;
  private final WrapperOptions jdbcOptions;

  FieldPolicyLookupImpl(NamedParameterJdbcOperations jdbc, EntityManager entityManager) {
    this.jdbc = jdbc;
    this.entityManager = entityManager;
    var factory = entityManager.getEntityManagerFactory().unwrap(SessionFactoryImplementor.class);
    var entity = factory.getMappingMetamodel().getEntityDescriptor(FieldPolicy.class);
    // Read the timestamp with the same dialect-specific conversion as the entity.
    var createdAt = (BasicValuedModelPart) entity.findAttributeMapping("createdAt");
    this.createdAtExtractor = createdAt.getJdbcMapping().getJdbcValueExtractor();
    this.jdbcOptions = factory.getWrapperOptions();
  }

  @Override
  public Optional<Long> findEnabledPolicyId(Long tenantId, String resourceKind, Collection<String> fieldNames) {
    if (fieldNames.isEmpty()) return Optional.empty();

    // A JPA transaction can still have policy changes waiting to be flushed.
    if (TransactionSynchronizationManager.isActualTransactionActive()) {
      List<?> matches = entityManager.createNativeQuery(FIND_ENABLED)
          .setParameter("tenantId", tenantId)
          .setParameter("resourceKind", resourceKind)
          .setParameter("fieldNames", fieldNames)
          .getResultList();
      return matches.stream().map(Number.class::cast).map(Number::longValue).findFirst();
    }

    return jdbc.queryForList(FIND_ENABLED, parameters(tenantId, resourceKind, fieldNames), Long.class)
        .stream().findFirst();
  }

  @Override
  public List<FieldPolicy> findByTenantIdAndResourceKindAndFieldNameInAndEnabledTrue(
      Long tenantId, String resourceKind, Collection<String> fieldNames) {
    if (fieldNames.isEmpty()) return List.of();

    // Preserve automatic flush and managed entities inside the caller's transaction.
    if (TransactionSynchronizationManager.isActualTransactionActive()) {
      @SuppressWarnings("unchecked")
      List<FieldPolicy> matches = entityManager.createNativeQuery(FIND_POLICIES, FieldPolicy.class)
          .setParameter("tenantId", tenantId)
          .setParameter("resourceKind", resourceKind)
          .setParameter("fieldNames", fieldNames)
          .getResultList();
      return matches;
    }

    return jdbc.query(FIND_POLICIES, parameters(tenantId, resourceKind, fieldNames),
        (row, rowNumber) -> readPolicy(row));
  }

  private static MapSqlParameterSource parameters(Long tenantId, String resourceKind, Collection<String> fieldNames) {
    return new MapSqlParameterSource()
        .addValue("tenantId", tenantId)
        .addValue("resourceKind", resourceKind)
        .addValue("fieldNames", fieldNames);
  }

  private FieldPolicy readPolicy(ResultSet row) throws SQLException {
    var policy = new FieldPolicy();
    policy.setId(row.getLong("id"));
    policy.setTenantId(row.getLong("tenant_id"));
    policy.setResourceKind(row.getString("resource_kind"));
    policy.setFieldName(row.getString("field_name"));
    policy.setClassification(row.getString("classification"));
    policy.setMasked(row.getBoolean("masked"));
    policy.setMaskPattern(row.getString("mask_pattern"));
    policy.setViewPermission(row.getString("view_permission"));
    policy.setEditPermission(row.getString("edit_permission"));
    policy.setSearchPermission(row.getString("search_permission"));
    policy.setExportPermission(row.getString("export_permission"));
    policy.setEnabled(row.getBoolean("enabled"));
    policy.setCreatedAt((Instant) createdAtExtractor.extract(row, row.findColumn("created_at"), jdbcOptions));
    return policy;
  }
}
