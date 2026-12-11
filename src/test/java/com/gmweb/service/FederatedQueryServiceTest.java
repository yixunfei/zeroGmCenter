package com.gmweb.service;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.gmweb.security.TenantContext;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

class FederatedQueryServiceTest {
  @AfterEach
  void clear() {
    TenantContext.clear();
  }

  private QueryEngineService engine(String leftColumn, String rightColumn) {
    QueryEngineService queries = mock(QueryEngineService.class);
    when(queries.runPublished(eq("left"), any()))
        .thenReturn(
            new QueryEngineService.QueryPage(
                List.of(leftColumn), List.of(), 0, 0, 10, List.of(), false));
    when(queries.runPublished(eq("right"), any()))
        .thenReturn(
            new QueryEngineService.QueryPage(
                List.of(rightColumn), List.of(), 0, 0, 10, List.of(), false));
    return queries;
  }

  @Test
  void rejectsUnselectedJoinKey() {
    TenantContext.set(1L);
    FederatedQueryService service =
        new FederatedQueryService(engine("id", "score"), mock(AuditService.class));
    org.assertj.core.api.Assertions.assertThatThrownBy(
            () ->
                service.preview(
                    Map.of(
                        "leftQueryKey",
                        "left",
                        "rightQueryKey",
                        "right",
                        "leftKey",
                        "missing",
                        "rightKey",
                        "score")))
        .hasMessageContaining("leftKey");
  }

  /**
   * Federation is an end-user feature, so it must route both sides through the published-only entry
   * point; the draft-preview entry point is never reachable from here.
   */
  @Test
  void federatedExecutionOnlyUsesThePublishedEntryPoint() {
    TenantContext.set(1L);
    QueryEngineService queries = engine("id", "score");
    FederatedQueryService service = new FederatedQueryService(queries, mock(AuditService.class));
    service.preview(
        Map.of(
            "leftQueryKey",
            "left",
            "rightQueryKey",
            "right",
            "leftKey",
            "id",
            "rightKey",
            "score"));
    verify(queries).runPublished(eq("left"), any());
    verify(queries).runPublished(eq("right"), any());
    verify(queries, never()).run(any(), any());
  }

  /** An unpublished side surfaces as a stable failure instead of a half-joined result. */
  @Test
  void unpublishedSideFailsTheRun() {
    TenantContext.set(1L);
    QueryEngineService queries = mock(QueryEngineService.class);
    when(queries.runPublished(any(), any()))
        .thenThrow(new IllegalStateException("Query definition is not published"));
    FederatedQueryService service = new FederatedQueryService(queries, mock(AuditService.class));
    org.assertj.core.api.Assertions.assertThatThrownBy(
            () ->
                service.run(
                    Map.of(
                        "leftQueryKey",
                        "left",
                        "rightQueryKey",
                        "right",
                        "leftKey",
                        "id",
                        "rightKey",
                        "score")))
        .hasMessageContaining("not published");
  }

  @Test
  void capsTheWholeJoinAndKeepsSchemaWhenFirstRowIsUnmatched() {
    QueryEngineService queries = mock(QueryEngineService.class);
    when(queries.runPublished(eq("left"), any()))
        .thenReturn(
            new QueryEngineService.QueryPage(
                List.of("id"),
                List.of(Map.of("id", 0), Map.of("id", 1), Map.of("id", 1)),
                3,
                0,
                3,
                List.of(),
                false));
    when(queries.runPublished(eq("right"), any()))
        .thenReturn(
            new QueryEngineService.QueryPage(
                List.of("id", "score"),
                List.of(Map.of("id", 1, "score", 10), Map.of("id", 1, "score", 20)),
                2,
                0,
                3,
                List.of(),
                false));
    var result =
        new FederatedQueryService(queries, mock(AuditService.class))
            .run(
                Map.of(
                    "leftQueryKey",
                    "left",
                    "rightQueryKey",
                    "right",
                    "leftKey",
                    "id",
                    "rightKey",
                    "id",
                    "maxRows",
                    3));
    org.assertj.core.api.Assertions.assertThat((List<?>) result.get("rows")).hasSize(3);
    org.assertj.core.api.Assertions.assertThat(result.get("columns"))
        .isEqualTo(List.of("id", "right.id", "right.score"));
    Map<?, ?> first = (Map<?, ?>) ((List<?>) result.get("rows")).get(0);
    org.assertj.core.api.Assertions.assertThat(first.get("right.score")).isNull();
  }

  @Test
  void nullKeysDoNotJoinButEquivalentNumbersDo() {
    QueryEngineService queries = mock(QueryEngineService.class);
    Map<String, Object> nullRow = new java.util.HashMap<>();
    nullRow.put("id", null);
    when(queries.runPublished(eq("left"), any()))
        .thenReturn(
            new QueryEngineService.QueryPage(
                List.of("id"), List.of(nullRow, Map.of("id", 1)), 2, 0, 10, List.of(), false));
    when(queries.runPublished(eq("right"), any()))
        .thenReturn(
            new QueryEngineService.QueryPage(
                List.of("id"),
                List.of(nullRow, Map.of("id", new java.math.BigDecimal("1.00"))),
                2,
                0,
                10,
                List.of(),
                false));
    var result =
        new FederatedQueryService(queries, mock(AuditService.class))
            .run(
                Map.of(
                    "leftQueryKey",
                    "left",
                    "rightQueryKey",
                    "right",
                    "leftKey",
                    "id",
                    "rightKey",
                    "id",
                    "joinType",
                    "INNER"));
    org.assertj.core.api.Assertions.assertThat((List<?>) result.get("rows")).hasSize(1);
  }
}
