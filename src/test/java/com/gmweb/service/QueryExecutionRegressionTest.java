package com.gmweb.service;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.gmweb.model.QueryDefinition;
import com.gmweb.platform.InMemoryCacheStore;
import com.gmweb.repo.*;
import com.gmweb.security.*;
import java.util.*;
import org.junit.jupiter.api.*;

class QueryExecutionRegressionTest {
  private final QueryDefinitionRepository definitions = mock(QueryDefinitionRepository.class);
  private final FieldPolicyService policies = mock(FieldPolicyService.class);
  private final DataSourceQueryService external = mock(DataSourceQueryService.class);
  private final QueryDefinition definition = new QueryDefinition();
  private QueryEngineService engine;

  @BeforeEach
  void setup() {
    TenantContext.set(2L);
    TenantContext.setActor("alice");
    definition.setId(10L);
    definition.setTenantId(2L);
    definition.setQueryKey("external");
    definition.setSourceKind("HTTP_JSON");
    definition.setSourceRef("5");
    definition.setStatus("PUBLISHED");
    definition.setDefinitionJson("{\"fields\":[\"id\"]}");
    when(definitions.findByTenantIdAndQueryKey(2L, "external")).thenReturn(Optional.of(definition));
    when(external.selectedFields(any(ExternalQueryInput.class))).thenReturn(List.of("id"));
    when(policies.decide(anyString(), anyString(), any()))
        .thenReturn(new FieldPolicyService.Decision(true, false, null, null));
    when(policies.maskRow(anyString(), any())).thenAnswer(i -> i.getArgument(1));
    when(external.run(eq(definition), any()))
        .thenReturn(
            new QueryEngineService.QueryPage(
                List.of("id"), List.of(Map.of("id", 1)), 1, 0, 20, List.of(), false));
    engine =
        new QueryEngineService(
            definitions,
            mock(SavedViewRepository.class),
            new QuerySourceRegistry(),
            policies,
            mock(AuthorizationService.class),
            new InMemoryCacheStore(),
            mock(MetricsService.class),
            new ObjectMapper(),
            1000,
            30,
            10,
            5000,
            external);
  }

  @AfterEach
  void clear() {
    TenantContext.clear();
  }

  @Test
  void externalQueriesUseTheirFieldsAndApplyMasking() {
    when(policies.maskRow(eq("5"), any())).thenReturn(Map.of("id", "masked"));
    assertThat(engine.runPublished("external", Map.of()).rows())
        .containsExactly(Map.of("id", "masked"));
  }

  @Test
  void cacheSeparatesParametersScopesAndPolicyChangesAndCanRefresh() {
    Map<String, Object> first = Map.of("cache", true, "parameters", Map.of("id", 1));
    engine.runPublished("external", first);
    assertThat(engine.runPublished("external", first).cached()).isTrue();
    engine.runPublished("external", Map.of("cache", true, "parameters", Map.of("id", 2)));
    TenantContext.setGame(2L);
    engine.runPublished("external", first);
    when(policies.decide(anyString(), anyString(), any()))
        .thenReturn(new FieldPolicyService.Decision(true, true, "FULL", null));
    engine.runPublished("external", first);
    engine.runPublished(
        "external", Map.of("cache", true, "refresh", true, "parameters", Map.of("id", 1)));
    verify(external, times(5)).run(eq(definition), any());
  }

  @Test
  void anotherTenantsPublishedDefinitionIsNotPublic() {
    QueryDefinition other = new QueryDefinition();
    other.setTenantId(3L);
    other.setStatus("PUBLISHED");
    other.setSourceKind("JPA");
    when(definitions.findByQueryKey("missing")).thenReturn(List.of(other));
    assertThatThrownBy(() -> engine.definition("missing")).hasMessageContaining("not found");
  }
}
