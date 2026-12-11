package com.gmweb.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.gmweb.model.QueryDefinition;
import com.gmweb.platform.CacheStore;
import com.gmweb.repo.QueryDefinitionRepository;
import com.gmweb.repo.SavedViewRepository;
import com.gmweb.security.AuthorizationService;
import jakarta.persistence.EntityManagerFactory;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

class LegacyExportApprovalSwitchTest {
  private static final String PROPERTY = "app.platform.query.approval-threshold-rows";
  private final ApplicationContextRunner context = new ApplicationContextRunner()
      .withBean(QueryDefinitionRepository.class, () -> mock(QueryDefinitionRepository.class))
      .withBean(SavedViewRepository.class, () -> mock(SavedViewRepository.class))
      .withBean(QuerySourceRegistry.class, () -> mock(QuerySourceRegistry.class))
      .withBean(FieldPolicyService.class, () -> mock(FieldPolicyService.class))
      .withBean(AuthorizationService.class, () -> mock(AuthorizationService.class))
      .withBean(CacheStore.class, () -> mock(CacheStore.class))
      .withBean(MetricsService.class, () -> mock(MetricsService.class))
      .withBean(ObjectMapper.class, ObjectMapper::new)
      .withBean(DataSourceQueryService.class, () -> mock(DataSourceQueryService.class))
      .withBean(EntityManagerFactory.class, () -> mock(EntityManagerFactory.class))
      .withUserConfiguration(QueryEngineService.class);

  @ParameterizedTest
  @ValueSource(ints = {5000, 0, -1})
  void positiveDefinitionOverridesAndNonPositiveDefinitionInherits(int global) {
    context.withPropertyValues(PROPERTY + "=" + global).run(started -> {
      QueryEngineService queries = started.getBean(QueryEngineService.class);
      QueryDefinition definition = new QueryDefinition();
      assertThat(queries.requiresExportApproval(definition)).isTrue();
      definition.setExportApprovalThreshold(0);
      assertThat(queries.requiresExportApproval(definition)).isEqualTo(global > 0);
      definition.setExportApprovalThreshold(-1);
      assertThat(queries.requiresExportApproval(definition)).isEqualTo(global > 0);
    });
  }

  @Test
  void missingConfigurationRequiresApprovalForAnInheritedDefinition() {
    context.run(started -> {
      QueryDefinition definition = new QueryDefinition();
      definition.setExportApprovalThreshold(0);
      assertThat(started.getBean(QueryEngineService.class).requiresExportApproval(definition)).isTrue();
    });
  }

  @ParameterizedTest
  @ValueSource(strings = {"", "1.5", "2147483648"})
  void invalidConfigurationFailsContextStartup(String value) {
    context.withPropertyValues(PROPERTY + "=" + value)
        .run(started -> assertThat(started.getStartupFailure())
            .hasRootCauseInstanceOf(NumberFormatException.class));
  }
}
