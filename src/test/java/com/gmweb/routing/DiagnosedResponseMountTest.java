package com.gmweb.routing;

import com.fasterxml.jackson.databind.JsonNode;
import com.gmweb.security.TenantContext;
import com.gmweb.web.ApiResponse;
import com.gmweb.web.DiagnosedResponse;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * H07-QUERY-DIAGNOSTICS-MOUNT-IMPLEMENTATION (D01) targeted tests of the three wired endpoints
 * (mount design §4 chain 3/chain 4; M-C4 puts the implementation-level serialization assertions here).
 *
 * <p>Everything is a pure mount assertion: the fixtures are the shared read-only builders of the factory
 * tests, the factory whitelist itself is never re-tested beyond the P1 same-source check and no executor,
 * planner, describer or session behavior is exercised. The pre-wiring counterexample (a FORBIDDEN rejection
 * path without any diagnosis decision) is recorded in the D01 evidence: before this slice the main source
 * had no {@code QueryDiagnosticsFactory} caller at all, so the skip judgment below is the new mount-layer
 * logic verified after implementation.</p>
 */
class DiagnosedResponseMountTest {

  private static final String PREVIEW_PATH = "/api/data-platform/read/7/multi-target/preview";
  private static final String NEXT_PATH = "/api/data-platform/read/7/multi-target/preview/next";
  private static final String PREVIEW_BODY = "{\"targets\":[],\"fields\":[\"player_id\"],\"filters\":[],"
      + "\"sort\":[],\"limit\":20,\"mode\":\"UNORDERED\",\"dedup\":\"NONE\"}";
  private static final String NEXT_BODY = "{\"token\":\"mt_1e9f-token\",\"page\":2}";

  private final MultiTargetPlanner planner = mock(MultiTargetPlanner.class);
  private final MultiTargetReadRunner runner = mock(MultiTargetReadRunner.class);
  /** Direct handle for the unit-level mount assertions on the rejection handler. */
  private final MultiTargetQueryController controller =
      new MultiTargetQueryController(planner, mock(MultiTargetDescriber.class), runner);
  private final MockMvc mvc = MockMvcBuilders.standaloneSetup(controller).build();

  @AfterEach void clearTenantThreadState() { TenantContext.clear(); }

  /** M-C4: a null diagnostics document serializes key-for-key identical to the plain envelope (M-3/M-4). */
  @Test void noDiagnosisResponseSerializesKeyForIdenticalToThePlainEnvelope() {
    TenantContext.setTrace("tr-mount-0");
    MultiTargetReadResult result = QueryDiagnosticsFactoryFixtures.firstPageOrderedNone();

    ApiResponse<MultiTargetReadResult> okEnvelope = ApiResponse.ok(result);
    DiagnosedResponse<MultiTargetReadResult> mountedOk = DiagnosedResponse.attach(okEnvelope, null);
    JsonNode okPlain = QueryDiagnosticsFactoryFixtures.toJson(okEnvelope);
    JsonNode okMounted = QueryDiagnosticsFactoryFixtures.toJson(mountedOk);
    assertThat(okMounted).isEqualTo(okPlain);
    assertThat(QueryDiagnosticsFactoryFixtures.fieldNames(okMounted))
        .containsExactlyInAnyOrder("success", "data", "message", "traceId");
    assertThat(okMounted.has("diagnostics")).isFalse();

    ApiResponse<Void> failureEnvelope =
        ApiResponse.failure("MULTI_TARGET_FORBIDDEN", "当前账号没有所选目标的读取授权", false);
    DiagnosedResponse<Void> mountedFailure = DiagnosedResponse.attach(failureEnvelope, null);
    JsonNode failurePlain = QueryDiagnosticsFactoryFixtures.toJson(failureEnvelope);
    JsonNode failureMounted = QueryDiagnosticsFactoryFixtures.toJson(mountedFailure);
    assertThat(failureMounted).isEqualTo(failurePlain);
    assertThat(QueryDiagnosticsFactoryFixtures.fieldNames(failureMounted))
        .containsExactlyInAnyOrder("success", "message", "traceId", "error");
    assertThat(failureMounted.has("diagnostics")).isFalse();
  }

  /** Success chain: the mounted top-level diagnostics segment equals the factory document serialized directly. */
  @Test void multiTargetReadSuccessMountsTheFactoryDocumentVerbatimAtTopLevel() {
    TenantContext.setTrace("tr-mount-1");
    MultiTargetReadResult result = QueryDiagnosticsFactoryFixtures.firstPageOrderedNone();
    QueryDiagnosticsFactory.QueryDiagnostics direct = QueryDiagnosticsFactory.forMultiTargetRead(result);
    JsonNode directNode = QueryDiagnosticsFactoryFixtures.toJson(direct);

    DiagnosedResponse<MultiTargetReadResult> mounted =
        DiagnosedResponse.attach(ApiResponse.ok(result), direct);
    JsonNode mountedNode = QueryDiagnosticsFactoryFixtures.toJson(mounted);

    assertThat(mountedNode.get("diagnostics")).isEqualTo(directNode);
    assertThat(QueryDiagnosticsFactoryFixtures.fieldNames(mountedNode))
        .containsExactlyInAnyOrder("success", "data", "message", "traceId", "diagnostics");
    // R10 §15.1 shape spot checks; the data segment is untouched by the mount.
    assertThat(mountedNode.get("success").asBoolean()).isTrue();
    assertThat(mountedNode.has("error")).isFalse();
    assertThat(mountedNode.get("data").get("planId").asText()).isEqualTo("plan-fixture");
    JsonNode diagnostics = mountedNode.get("diagnostics");
    assertThat(diagnostics.get("schemaVersion").asText()).isEqualTo("query-diagnostics/1");
    assertThat(diagnostics.get("scope").asText()).isEqualTo("REQUEST");
    assertThat(diagnostics.get("targetCount").asInt()).isEqualTo(2);
    assertThat(diagnostics.get("mode").asText()).isEqualTo("ORDERED");
    assertThat(diagnostics.get("dedup").asText()).isEqualTo("NONE");
    assertThat(diagnostics.get("next").get("pageToken").asText()).isEqualTo("mt_1e9f-token");
    assertThat(diagnostics.get("next").get("nextPage").asInt()).isEqualTo(2);
    assertThat(diagnostics.get("targets").get(1).get("rows").asLong()).isEqualTo(50L);
    assertThat(diagnostics.get("failure")).isNull();
  }

  /**
   * M-5/§5.2: the authorization codes mount no diagnostics (unit-level, handler frame); a non-authorization
   * rejection keeps P1 - {@code error.code} is the same source value as {@code diagnostics.failure.code}.
   */
  @Test void authorizationRejectionMountsNoDiagnosticsWhileRequestInvalidKeepsTheSameSourceCode() {
    MultiTargetRejection forbidden = MultiTargetRejection.of(
        MultiTargetRejection.Code.FORBIDDEN, "mt_other_owner_plan", 3, 2);
    ResponseEntity<DiagnosedResponse<Void>> forbiddenResponse = controller.rejected(forbidden);
    DiagnosedResponse<Void> forbiddenBody = forbiddenResponse.getBody();
    assertThat(forbiddenBody).isNotNull();
    assertThat(forbiddenBody.diagnostics()).isNull();
    assertThat(forbiddenBody.error().code()).isEqualTo("MULTI_TARGET_FORBIDDEN");
    assertThat(forbiddenBody.success()).isFalse();

    MultiTargetRejection invalid = MultiTargetRejection.of(
        MultiTargetRejection.Code.REQUEST_INVALID, "", 0, MultiTargetRejection.NO_TARGET_ORDINAL);
    ResponseEntity<DiagnosedResponse<Void>> invalidResponse = controller.rejected(invalid);
    DiagnosedResponse<Void> invalidBody = invalidResponse.getBody();
    assertThat(invalidBody).isNotNull();
    assertThat(invalidBody.diagnostics()).isNotNull();
    assertThat(invalidBody.diagnostics().failure()).isNotNull();
    assertThat(invalidBody.error().code()).isEqualTo(invalidBody.diagnostics().failure().code());
    assertThat(invalidBody.error().code()).isEqualTo("MULTI_TARGET_REQUEST_INVALID");
    assertThat(invalidBody.diagnostics().targetCount()).isZero();
  }

  /** Chain 3 over HTTP: preview and next deliver the same mounted top-level diagnostics and envelope data. */
  @Test void previewAndNextMountTopLevelDiagnosticsAndKeepTheEnvelopeShape() throws Exception {
    TenantContext.setTrace("tr-mount-2");
    when(runner.open(any(), any(), any())).thenReturn(QueryDiagnosticsFactoryFixtures.firstPageOrderedNone());
    String preview = mvc.perform(post(PREVIEW_PATH).contentType(MediaType.APPLICATION_JSON).content(PREVIEW_BODY))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.success").value(true))
        .andExpect(jsonPath("$.data.planId").value("plan-fixture"))
        .andExpect(jsonPath("$.diagnostics.targetCount").value(2))
        .andExpect(jsonPath("$.diagnostics.mode").value("ORDERED"))
        .andExpect(jsonPath("$.diagnostics.next.pageToken").value("mt_1e9f-token"))
        .andExpect(jsonPath("$.diagnostics.failure").doesNotExist())
        .andReturn().getResponse().getContentAsString();
    assertThat(preview).contains("\"diagnostics\"");

    when(runner.nextPage(7L, "mt_1e9f-token", 2)).thenReturn(QueryDiagnosticsFactoryFixtures.firstPageOrderedNone());
    String next = mvc.perform(post(NEXT_PATH).contentType(MediaType.APPLICATION_JSON).content(NEXT_BODY))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.success").value(true))
        .andExpect(jsonPath("$.data.planId").value("plan-fixture"))
        .andExpect(jsonPath("$.diagnostics.targetCount").value(2))
        .andExpect(jsonPath("$.diagnostics.targets[0].ordinal").value(0))
        .andExpect(jsonPath("$.diagnostics.targets[0].rows").value(50))
        .andExpect(jsonPath("$.diagnostics.targets[1].hasMore").value(true))
        .andReturn().getResponse().getContentAsString();
    assertThat(next).contains("\"diagnostics\"");
  }

  /** Chain 4 over HTTP: the status mapping is unchanged and only non-authorization codes carry diagnostics. */
  @Test void rejectionStatusMappingIsUnchangedAndOnlyNonAuthorizationCodesCarryDiagnostics() throws Exception {
    doThrow(MultiTargetRejection.of(MultiTargetRejection.Code.FORBIDDEN, "mt_other_owner_plan", 3, 2))
        .when(runner).open(any(), any(), any());
    String forbidden = mvc.perform(post(PREVIEW_PATH).contentType(MediaType.APPLICATION_JSON).content(PREVIEW_BODY))
        .andExpect(status().isForbidden())
        .andExpect(jsonPath("$.error.code").value("MULTI_TARGET_FORBIDDEN"))
        .andExpect(jsonPath("$.message").value("当前账号没有所选目标的读取授权"))
        .andExpect(jsonPath("$.diagnostics").doesNotExist())
        .andReturn().getResponse().getContentAsString();
    assertThat(forbidden).doesNotContain("diagnostics");

    doThrow(MultiTargetRejection.of(MultiTargetRejection.Code.REVOKED, "mt_revoked_plan", 2, 1))
        .when(runner).open(any(), any(), any());
    mvc.perform(post(PREVIEW_PATH).contentType(MediaType.APPLICATION_JSON).content(PREVIEW_BODY))
        .andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.error.code").value("MULTI_TARGET_REVOKED"))
        .andExpect(jsonPath("$.diagnostics").doesNotExist());

    doThrow(MultiTargetRejection.of(MultiTargetRejection.Code.CONTINUATION_INVALID, "mt_ended_plan", 2,
        MultiTargetRejection.NO_TARGET_ORDINAL)).when(runner).open(any(), any(), any());
    mvc.perform(post(PREVIEW_PATH).contentType(MediaType.APPLICATION_JSON).content(PREVIEW_BODY))
        .andExpect(status().isConflict())
        .andExpect(jsonPath("$.error.code").value("MULTI_TARGET_CONTINUATION_INVALID"))
        .andExpect(jsonPath("$.diagnostics.failure.code").value("MULTI_TARGET_CONTINUATION_INVALID"));

    doThrow(MultiTargetRejection.of(MultiTargetRejection.Code.REQUEST_INVALID, "", 0,
        MultiTargetRejection.NO_TARGET_ORDINAL)).when(runner).open(any(), any(), any());
    mvc.perform(post(PREVIEW_PATH).contentType(MediaType.APPLICATION_JSON).content(PREVIEW_BODY))
        .andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.error.code").value("MULTI_TARGET_REQUEST_INVALID"))
        .andExpect(jsonPath("$.diagnostics.failure.code").value("MULTI_TARGET_REQUEST_INVALID"));
  }
}
