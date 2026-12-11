package com.gmweb.routing;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.gmweb.datasource.DataContract.Field;
import com.gmweb.datasource.DataContract.ReadResult;
import com.gmweb.datasource.DataContract.ValueType;
import com.gmweb.datasource.ConnectionFailure;
import com.gmweb.routing.RoutingContract.Context;
import com.gmweb.routing.RoutingContract.PreviewRequest;
import com.gmweb.security.TenantContext;
import com.gmweb.web.ApiResponse;
import com.gmweb.web.DiagnosedResponse;
import com.gmweb.web.OperationExceptionHandler;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * H07-QUERY-DIAGNOSTICS-MOUNT-SINGLE-TARGET (D01) targeted tests of the wired single-target success chain
 * (mount design §4.1, chain 1; M-C4 puts the implementation-level serialization assertions here).
 *
 * <p>Pure mount assertions only: the service is mocked, the factory whitelist is not re-tested (the single-target
 * projection acceptance stays in {@link QueryDiagnosticsFactoryTest}) and no planner, connector, database or
 * authorization backend is exercised. The failure chain is the E-5 boundary made explicit: any exception keeps
 * the accepted global-handler shape with no diagnostics segment and no fabricated ReadResult.</p>
 */
class DatasetQuerySingleTargetMountTest {

  private static final String PREVIEW_PATH = "/api/data-platform/read/7/preview";
  private static final String PREVIEW_BODY =
      "{\"context\":{},\"fields\":[\"name\"],\"filters\":[],\"sort\":[],\"limit\":20}";

  private final DatasetQueryService queries = mock(DatasetQueryService.class);
  private final DatasetQueryController controller = new DatasetQueryController(
      mock(DatasetCatalogService.class), mock(DatasetAuthorization.class), queries,
      mock(RoutingContextService.class), mock(DatasetQueryPlanner.class), mock(DatasetFieldAccess.class),
      mock(DatasetRoutingService.class), mock(com.gmweb.questions.QuestionService.class));
  private final MockMvc mvc = MockMvcBuilders.standaloneSetup(controller)
      .setControllerAdvice(new OperationExceptionHandler()).build();

  private final PreviewRequest request =
      new PreviewRequest(new Context(null, null, null, null), List.of("name"), List.of(), List.of(), 20);

  @AfterEach void clearTenantThreadState() { TenantContext.clear(); }

  /** The two real ResultCollector completeness shapes (truncated=false => COMPLETE, true => PREVIEW_LIMIT). */
  private static ReadResult delivered(boolean truncated, String completeness) {
    List<Field> fields = List.of(new Field("name", ValueType.STRING, false));
    List<Map<String, Object>> rows = List.of(Map.of("name", "Ada"), Map.of("name", "Bob"));
    return new ReadResult(fields, rows, truncated, completeness, 12L);
  }

  /**
   * Chain 1 unit core for both completeness values: the envelope is preserved key-for-key (data/message/traceId,
   * no error) and the factory document is mounted verbatim at the top level; the single-target entry carries only
   * the rows/hasMore convention fields and no mode/dedup/dedupState/next/failure ever appears (mount design §3.2
   * example 1, B-20).
   */
  @Test void readSuccessMountsTheFactoryDocumentVerbatimAndKeepsTheEnvelopeForBothCompletenessValues() {
    for (ReadResult complete : List.of(delivered(false, "COMPLETE"), delivered(true, "PREVIEW_LIMIT"))) {
      TenantContext.setTrace("tr-single-0");
      when(queries.read(7L, request, "reader", false)).thenReturn(complete);

      DiagnosedResponse<ReadResult> mounted = controller.read(7L, request, false, () -> "reader");
      JsonNode mountedNode = QueryDiagnosticsFactoryFixtures.toJson(mounted);

      ObjectNode expected = QueryDiagnosticsFactoryFixtures.toJson(ApiResponse.ok(complete)).deepCopy();
      expected.set("diagnostics", QueryDiagnosticsFactoryFixtures.toJson(QueryDiagnosticsFactory.forSingleTarget(complete)));
      assertThat(mountedNode).isEqualTo(expected);
      assertThat(QueryDiagnosticsFactoryFixtures.fieldNames(mountedNode))
          .containsExactlyInAnyOrder("success", "data", "message", "traceId", "diagnostics");
      assertThat(mountedNode.get("message").asText()).isEqualTo("OK");
      assertThat(mountedNode.get("traceId").asText()).isEqualTo("tr-single-0");
      assertThat(mountedNode.has("error")).isFalse();
      assertThat(mountedNode.get("data")).isEqualTo(QueryDiagnosticsFactoryFixtures.toJson(complete));

      JsonNode diagnostics = mountedNode.get("diagnostics");
      assertThat(QueryDiagnosticsFactoryFixtures.fieldNames(diagnostics)).containsExactlyInAnyOrder(
          "schemaVersion", "scope", "targetCount", "continuationSupported", "completeness", "exportable", "targets");
      assertThat(diagnostics.get("schemaVersion").asText()).isEqualTo("query-diagnostics/1");
      assertThat(diagnostics.get("scope").asText()).isEqualTo("REQUEST");
      assertThat(diagnostics.get("targetCount").asInt()).isEqualTo(1);
      assertThat(diagnostics.get("continuationSupported").asBoolean()).isFalse();
      assertThat(diagnostics.get("exportable").asBoolean()).isFalse();
      assertThat(diagnostics.get("completeness").asText()).isEqualTo(complete.completeness());
      JsonNode entry = diagnostics.get("targets").get(0);
      assertThat(QueryDiagnosticsFactoryFixtures.fieldNames(entry)).containsExactlyInAnyOrder("rows", "hasMore");
      assertThat(entry.get("rows").asLong()).isEqualTo((long) complete.rows().size());
      assertThat(entry.get("hasMore").asBoolean()).isEqualTo(complete.truncated());
    }
  }

  /** Chain 1 over HTTP: a COMPLETE result keeps the envelope and mounts the top-level diagnostics segment. */
  @Test void readOverHttpDeliversCompleteResultsWithTopLevelDiagnosticsAndIntactData() throws Exception {
    TenantContext.setTrace("tr-single-1");
    when(queries.read(eq(7L), any(), eq("reader"), eq(false))).thenReturn(delivered(false, "COMPLETE"));
    String body = mvc.perform(post(PREVIEW_PATH).contentType(MediaType.APPLICATION_JSON).content(PREVIEW_BODY)
            .principal(() -> "reader"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.success").value(true))
        .andExpect(jsonPath("$.message").value("OK"))
        .andExpect(jsonPath("$.traceId").value("tr-single-1"))
        .andExpect(jsonPath("$.data.fields[0].name").value("name"))
        .andExpect(jsonPath("$.data.rows[0].name").value("Ada"))
        .andExpect(jsonPath("$.data.truncated").value(false))
        .andExpect(jsonPath("$.data.completeness").value("COMPLETE"))
        .andExpect(jsonPath("$.data.elapsedMs").value(12))
        .andExpect(jsonPath("$.error").doesNotExist())
        .andExpect(jsonPath("$.diagnostics.targetCount").value(1))
        .andExpect(jsonPath("$.diagnostics.completeness").value("COMPLETE"))
        .andExpect(jsonPath("$.diagnostics.targets[0].rows").value(2))
        .andExpect(jsonPath("$.diagnostics.targets[0].hasMore").value(false))
        .andExpect(jsonPath("$.diagnostics.targets[0].ordinal").doesNotExist())
        .andExpect(jsonPath("$.diagnostics.targets[0].state").doesNotExist())
        .andExpect(jsonPath("$.diagnostics.targets[0].callFacts").doesNotExist())
        .andExpect(jsonPath("$.diagnostics.mode").doesNotExist())
        .andExpect(jsonPath("$.diagnostics.next").doesNotExist())
        .andExpect(jsonPath("$.diagnostics.failure").doesNotExist())
        .andReturn().getResponse().getContentAsString();
    assertThat(body).contains("\"diagnostics\"");
  }

  /** Chain 1 over HTTP: a PREVIEW_LIMIT result keeps data.truncated and projects hasMore=true. */
  @Test void readOverHttpDeliversPreviewLimitResultsWithTheTruncatedFlagAndHasMore() throws Exception {
    TenantContext.setTrace("tr-single-2");
    when(queries.read(eq(7L), any(), eq("reader"), eq(false))).thenReturn(delivered(true, "PREVIEW_LIMIT"));
    mvc.perform(post(PREVIEW_PATH).contentType(MediaType.APPLICATION_JSON).content(PREVIEW_BODY)
            .principal(() -> "reader"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.success").value(true))
        .andExpect(jsonPath("$.data.truncated").value(true))
        .andExpect(jsonPath("$.data.completeness").value("PREVIEW_LIMIT"))
        .andExpect(jsonPath("$.error").doesNotExist())
        .andExpect(jsonPath("$.diagnostics.targetCount").value(1))
        .andExpect(jsonPath("$.diagnostics.completeness").value("PREVIEW_LIMIT"))
        .andExpect(jsonPath("$.diagnostics.targets[0].rows").value(2))
        .andExpect(jsonPath("$.diagnostics.targets[0].hasMore").value(true))
        .andExpect(jsonPath("$.diagnostics.failure").doesNotExist());
  }

  @Test void sourceTimeoutAndFailedShardsDoNotExposeRowsOrDriverDetails() throws Exception {
    doThrow(com.gmweb.datasource.SourceReadFailure.safe(new java.sql.SQLTimeoutException("secret driver detail")))
        .when(queries).read(eq(7L), any(), eq("reader"), eq(false));
    String timeout = mvc.perform(post(PREVIEW_PATH).contentType(MediaType.APPLICATION_JSON).content(PREVIEW_BODY)
            .principal(() -> "reader"))
        .andExpect(status().isGatewayTimeout())
        .andExpect(jsonPath("$.error.code").value("QUERY_TIMEOUT"))
        .andExpect(jsonPath("$.data").doesNotExist())
        .andReturn().getResponse().getContentAsString();
    assertThat(timeout).doesNotContain("secret driver detail");

    doThrow(new com.gmweb.datasource.SourceReadFailure(com.gmweb.datasource.SourceReadFailure.Reason.PARTIAL))
        .when(queries).read(eq(7L), any(), eq("reader"), eq(false));
    mvc.perform(post(PREVIEW_PATH).contentType(MediaType.APPLICATION_JSON).content(PREVIEW_BODY).principal(() -> "reader"))
        .andExpect(status().isBadGateway())
        .andExpect(jsonPath("$.error.code").value("QUERY_PARTIAL_SOURCE"))
        .andExpect(jsonPath("$.data").doesNotExist());

    doThrow(new com.gmweb.datasource.SourceReadFailure(com.gmweb.datasource.SourceReadFailure.Reason.SCHEMA_DRIFT))
        .when(queries).read(eq(7L), any(), eq("reader"), eq(false));
    mvc.perform(post(PREVIEW_PATH).contentType(MediaType.APPLICATION_JSON).content(PREVIEW_BODY).principal(() -> "reader"))
        .andExpect(status().isConflict())
        .andExpect(jsonPath("$.error.code").value("QUERY_SCHEMA_DRIFT"))
        .andExpect(jsonPath("$.error.retryable").value(true))
        .andExpect(jsonPath("$.data").doesNotExist())
        .andExpect(jsonPath("$.diagnostics").doesNotExist());
  }

  /**
   * E-5 boundary over HTTP: the failure and authorization chains stay exactly as accepted - the global handler
   * shapes (400/409/403), no diagnostics segment anywhere and no fabricated ReadResult (success=false, no data).
   */
  @Test void failureAndAuthorizationChainsKeepTheAcceptedHandlerShapeWithoutAnyDiagnostics() throws Exception {
    TenantContext.setTrace("tr-single-3");
    when(queries.read(eq(7L), any(), eq("reader"), eq(false))).thenThrow(new IllegalArgumentException("预览参数不合法"));
    String invalid = mvc.perform(post(PREVIEW_PATH).contentType(MediaType.APPLICATION_JSON).content(PREVIEW_BODY)
            .principal(() -> "reader"))
        .andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.success").value(false))
        .andExpect(jsonPath("$.error.code").value("VALIDATION_ERROR"))
        .andExpect(jsonPath("$.error.retryable").value(false))
        .andExpect(jsonPath("$.data").doesNotExist())
        .andExpect(jsonPath("$.diagnostics").doesNotExist())
        .andReturn().getResponse().getContentAsString();
    assertThat(invalid).doesNotContain("diagnostics");

    doThrow(new ConnectionFailure()).when(queries).read(eq(7L), any(), eq("reader"), eq(false));
    String failed = mvc.perform(post(PREVIEW_PATH).contentType(MediaType.APPLICATION_JSON).content(PREVIEW_BODY)
            .principal(() -> "reader"))
        .andExpect(status().isConflict())
        .andExpect(jsonPath("$.success").value(false))
        .andExpect(jsonPath("$.error.code").value("INVALID_STATE"))
        .andExpect(jsonPath("$.message").value("连接或读取失败，请检查地址、TLS、账号权限和超时设置；原始驱动信息已隐藏"))
        .andExpect(jsonPath("$.data").doesNotExist())
        .andExpect(jsonPath("$.diagnostics").doesNotExist())
        .andReturn().getResponse().getContentAsString();
    assertThat(failed).doesNotContain("diagnostics");

    doThrow(new AccessDeniedException("revoked")).when(queries).read(eq(7L), any(), eq("reader"), eq(false));
    String denied = mvc.perform(post(PREVIEW_PATH).contentType(MediaType.APPLICATION_JSON).content(PREVIEW_BODY)
            .principal(() -> "reader"))
        .andExpect(status().isForbidden())
        .andExpect(jsonPath("$.success").value(false))
        .andExpect(jsonPath("$.error.code").value("FORBIDDEN"))
        .andExpect(jsonPath("$.data").doesNotExist())
        .andExpect(jsonPath("$.diagnostics").doesNotExist())
        .andReturn().getResponse().getContentAsString();
    assertThat(denied).doesNotContain("diagnostics");
  }
}
