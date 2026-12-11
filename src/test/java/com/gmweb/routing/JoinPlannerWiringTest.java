package com.gmweb.routing;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.gmweb.datasource.ConnectorCatalog;
import com.gmweb.datasource.DataConnectionService;
import com.gmweb.questions.QuestionService;
import com.gmweb.security.AuthorizationService;
import com.gmweb.service.AuditService;
import com.gmweb.service.FieldPolicyService;
import jakarta.persistence.EntityManagerFactory;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

/**
 * H06-BOUNDED-JOIN-PLAN-IMPLEMENTATION R1 wiring gate: Spring component discovery must be able to instantiate the
 * production join planner, audit writer and the question snapshot port it reads. A class with more than one declared
 * constructor previously failed with {@code NoSuchMethodException} in a real container (H05-READ-WIRING-TEST-01), so
 * the single-constructor gate is kept for this entry as well. Mocked collaborators supply the dependency graph only:
 * no database, no connector, no full application context and no manual {@code new} of the classes under proof.
 */
class JoinPlannerWiringTest {
  @Test void theContainerInstantiatesTheJoinEntryWithWiredDependencies() {
    try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext()) {
      context.registerBean(AuthorizationService.class, () -> mock(AuthorizationService.class));
      context.registerBean(QuestionService.class, () -> mock(QuestionService.class));
      context.registerBean(DatasetAuthorization.class, () -> mock(DatasetAuthorization.class));
      context.registerBean(DatasetCatalogService.class, () -> mock(DatasetCatalogService.class));
      context.registerBean(DatasetRoutingService.class, () -> mock(DatasetRoutingService.class));
      context.registerBean(DatasetQueryPlanner.class, () -> mock(DatasetQueryPlanner.class));
      context.registerBean(DatasetFieldAccess.class, () -> mock(DatasetFieldAccess.class));
      context.registerBean(FieldPolicyService.class, () -> mock(FieldPolicyService.class));
      context.registerBean(DatasetResultMapper.class, () -> mock(DatasetResultMapper.class));
      context.registerBean(DataConnectionService.class, () -> mock(DataConnectionService.class));
      context.registerBean(ConnectorCatalog.class, () -> mock(ConnectorCatalog.class));
      context.registerBean(AuditService.class, () -> mock(AuditService.class));
      context.registerBean(EntityManagerFactory.class, () -> mock(EntityManagerFactory.class));
      context.registerBean(ObjectMapper.class, () -> new ObjectMapper());
      context.register(JoinAudit.class);
      context.register(JoinPlanner.class);
      context.refresh();

      JoinPlanner planner = context.getBean(JoinPlanner.class);
      assertThat(planner)
          .hasFieldOrPropertyWithValue("authorization", context.getBean(AuthorizationService.class))
          .hasFieldOrPropertyWithValue("questions", context.getBean(QuestionService.class))
          .hasFieldOrPropertyWithValue("datasetAuthorization", context.getBean(DatasetAuthorization.class))
          .hasFieldOrPropertyWithValue("catalog", context.getBean(DatasetCatalogService.class))
          .hasFieldOrPropertyWithValue("routing", context.getBean(DatasetRoutingService.class))
          .hasFieldOrPropertyWithValue("planner", context.getBean(DatasetQueryPlanner.class))
          .hasFieldOrPropertyWithValue("fields", context.getBean(DatasetFieldAccess.class))
          .hasFieldOrPropertyWithValue("policies", context.getBean(FieldPolicyService.class))
          .hasFieldOrPropertyWithValue("results", context.getBean(DatasetResultMapper.class))
          .hasFieldOrPropertyWithValue("connections", context.getBean(DataConnectionService.class))
          .hasFieldOrPropertyWithValue("connectors", context.getBean(ConnectorCatalog.class))
          .hasFieldOrPropertyWithValue("audit", context.getBean(JoinAudit.class));
      assertThat(context.getBean(JoinAudit.class))
          .hasFieldOrPropertyWithValue("audit", context.getBean(AuditService.class));
    }
  }

  /** Spring picks the single injection constructor: one declared constructor per class of this entry. */
  @Test void everyProductionClassOfThisEntryDeclaresExactlyOneConstructor() {
    assertThat(JoinPlanner.class.getDeclaredConstructors()).hasSize(1);
    assertThat(JoinAudit.class.getDeclaredConstructors()).hasSize(1);
    assertThat(JoinContract.class.getDeclaredConstructors()).hasSize(1);
    assertThat(JoinRejection.class.getDeclaredConstructors()).hasSize(1);
    assertThat(JoinPlan.class.getDeclaredConstructors()).hasSize(1);
  }
}
