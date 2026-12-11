package com.gmweb.routing;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.gmweb.datasource.DataConnectionService;
import com.gmweb.security.AuthorizationService;
import com.gmweb.service.FieldPolicyService;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

/**
 * H05-DESCRIBE-WIRING-01 and H05-READ-WIRING-TEST-01: Spring component discovery must be able to instantiate the
 * production controller, describer and read runner. The earlier classes previously offered more than one constructor
 * and failed with {@code NoSuchMethodException} when a real {@link AnnotationConfigApplicationContext} registered
 * them; this container-level proof keeps that closed and now covers the execution entry's own dependency graph.
 * Mocked collaborators supply the dependency graph only - no database, no connector, no full application, and no
 * manual {@code new} of the production classes under proof.
 */
class MultiTargetDescribeWiringTest {
  @Test void theContainerInstantiatesTheControllerDescriberAndRunnerWithWiredDependencies() {
    try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext()) {
      context.registerBean(MultiTargetPlanner.class, () -> mock(MultiTargetPlanner.class));
      context.registerBean(DataConnectionService.class, () -> mock(DataConnectionService.class));
      context.registerBean(MultiTargetAudit.class, () -> mock(MultiTargetAudit.class));
      context.registerBean(DatasetCatalogService.class, () -> mock(DatasetCatalogService.class));
      context.registerBean(DatasetRoutingService.class, () -> mock(DatasetRoutingService.class));
      context.registerBean(DatasetResultMapper.class, () -> mock(DatasetResultMapper.class));
      context.registerBean(DatasetAuthorization.class, () -> mock(DatasetAuthorization.class));
      context.registerBean(AuthorizationService.class, () -> mock(AuthorizationService.class));
      context.registerBean(FieldPolicyService.class, () -> mock(FieldPolicyService.class));
      context.registerBean(DatasetFieldAccess.class, () -> mock(DatasetFieldAccess.class));
      context.registerBean(ObjectMapper.class, () -> new ObjectMapper());
      context.registerBean(MultiTargetPreviewSessions.class,
          () -> new MultiTargetPreviewSessions(context.getBean(MultiTargetAudit.class)));
      context.register(MultiTargetDescriber.class);
      context.register(MultiTargetReadRunner.class);
      context.register(MultiTargetQueryController.class);
      context.refresh();

      MultiTargetDescriber describer = context.getBean(MultiTargetDescriber.class);
      MultiTargetReadRunner runner = context.getBean(MultiTargetReadRunner.class);
      MultiTargetQueryController controller = context.getBean(MultiTargetQueryController.class);
      assertThat(describer)
          .hasFieldOrPropertyWithValue("planner", context.getBean(MultiTargetPlanner.class))
          .hasFieldOrPropertyWithValue("connections", context.getBean(DataConnectionService.class))
          .hasFieldOrPropertyWithValue("audit", context.getBean(MultiTargetAudit.class))
          .hasFieldOrPropertyWithValue("json", context.getBean(ObjectMapper.class));
      assertThat(runner)
          .hasFieldOrPropertyWithValue("planner", context.getBean(MultiTargetPlanner.class))
          .hasFieldOrPropertyWithValue("describer", describer)
          .hasFieldOrPropertyWithValue("connections", context.getBean(DataConnectionService.class))
          .hasFieldOrPropertyWithValue("audit", context.getBean(MultiTargetAudit.class))
          .hasFieldOrPropertyWithValue("catalog", context.getBean(DatasetCatalogService.class))
          .hasFieldOrPropertyWithValue("routing", context.getBean(DatasetRoutingService.class))
          .hasFieldOrPropertyWithValue("results", context.getBean(DatasetResultMapper.class))
          .hasFieldOrPropertyWithValue("datasetAuthorization", context.getBean(DatasetAuthorization.class))
          .hasFieldOrPropertyWithValue("authorization", context.getBean(AuthorizationService.class))
          .hasFieldOrPropertyWithValue("policies", context.getBean(FieldPolicyService.class))
          .hasFieldOrPropertyWithValue("access", context.getBean(DatasetFieldAccess.class))
          .hasFieldOrPropertyWithValue("json", context.getBean(ObjectMapper.class))
          .hasFieldOrPropertyWithValue("sessions", context.getBean(MultiTargetPreviewSessions.class));
      assertThat(controller)
          .hasFieldOrPropertyWithValue("planner", context.getBean(MultiTargetPlanner.class))
          .hasFieldOrPropertyWithValue("describer", describer)
          .hasFieldOrPropertyWithValue("runner", runner);
    }
  }

  /** Spring picks the single injection constructor: one declared constructor per production class must stay true. */
  @Test void everyProductionClassOfThisEntryDeclaresExactlyOneConstructor() {
    assertThat(MultiTargetPlanner.class.getDeclaredConstructors()).hasSize(1);
    assertThat(MultiTargetDescriber.class.getDeclaredConstructors()).hasSize(1);
    assertThat(MultiTargetReadRunner.class.getDeclaredConstructors()).hasSize(1);
    assertThat(MultiTargetQueryController.class.getDeclaredConstructors()).hasSize(1);
    assertThat(MultiTargetDependencyGuard.class.getDeclaredConstructors()).hasSize(1);
    assertThat(MultiTargetPreviewSessions.class.getDeclaredConstructors()).hasSize(1);
    assertThat(MultiTargetPageExecutor.class.getDeclaredConstructors()).hasSize(1);
  }
}
