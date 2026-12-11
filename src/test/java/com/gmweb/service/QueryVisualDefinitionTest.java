package com.gmweb.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.gmweb.platform.CacheStore;
import com.gmweb.repo.QueryDefinitionRepository;
import com.gmweb.repo.SavedViewRepository;
import com.gmweb.security.AuthorizationService;
import com.gmweb.security.TenantContext;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

class QueryVisualDefinitionTest {
  @AfterEach void clear() { TenantContext.clear(); }

  private QueryEngineService service() {
    return new QueryEngineService(Mockito.mock(QueryDefinitionRepository.class), Mockito.mock(SavedViewRepository.class),
        new QuerySourceRegistry(), Mockito.mock(FieldPolicyService.class), Mockito.mock(AuthorizationService.class),
        Mockito.mock(CacheStore.class), Mockito.mock(MetricsService.class), new ObjectMapper(), 1000, 30, 10, 0);
  }

  @Test
  void exposesCatalogWithFieldCapabilitiesOnly() {
    TenantContext.set(1L);
    List<Map<String, Object>> catalog = service().catalog();
    assertThat(catalog).isNotEmpty();
    Map<String, Object> players = catalog.stream().filter(item -> "players".equals(item.get("key"))).findFirst().orElseThrow();
    assertThat(players.get("operators")).isInstanceOf(List.class);
    @SuppressWarnings("unchecked")
    List<Map<String, Object>> fields = (List<Map<String, Object>>) players.get("fields");
    assertThat(fields).anyMatch(field -> "nickname".equals(field.get("name")) && Boolean.TRUE.equals(field.get("filterable")));
  }

  @Test
  void rejectsUnknownFieldsAndUnsupportedOperators() {
    TenantContext.set(1L);
    QueryEngineService engine = service();
    assertThatThrownBy(() -> engine.saveDefinition(Map.of("queryKey", "bad.fields", "source", "players",
        "definition", Map.of("visual", true, "fields", List.of("secretColumn"))), "tester"))
        .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("Unknown field");
    assertThatThrownBy(() -> engine.saveDefinition(Map.of("queryKey", "bad.operator", "source", "players",
        "definition", Map.of("visual", true, "fields", List.of("nickname"), "filters", List.of(Map.of("field", "nickname", "operator", "DROP")))), "tester"))
        .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("operator");
    assertThatThrownBy(() -> engine.saveDefinition(Map.of("queryKey", "no.fields", "source", "players",
        "definition", Map.of("visual", true, "filters", List.of())), "tester"))
        .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("field");
    assertThatThrownBy(() -> engine.saveDefinition(Map.of("queryKey", "bad.page", "source", "players",
        "definition", Map.of("visual", true, "fields", List.of("nickname"), "pageSize", 100000)), "tester"))
        .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("pageSize");
  }
}
