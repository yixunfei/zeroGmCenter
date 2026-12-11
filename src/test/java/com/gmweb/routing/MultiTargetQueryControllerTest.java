package com.gmweb.routing;

import com.gmweb.datasource.DataContract.Filter;
import com.gmweb.datasource.DataContract.ValueType;
import com.gmweb.routing.MultiTargetContract;
import com.gmweb.routing.MultiTargetDescribeResult.ColumnEvidence;
import com.gmweb.routing.MultiTargetDescribeResult.PlanState;
import com.gmweb.routing.MultiTargetDescribeResult.TargetEvidence;
import com.gmweb.routing.MultiTargetDescribeResult.TargetState;
import com.gmweb.routing.MultiTargetPlan.Dependency;
import com.gmweb.routing.MultiTargetPlan.FrozenVersions;
import com.gmweb.routing.MultiTargetPlan.Plan;
import com.gmweb.routing.MultiTargetPlan.QuerySnapshot;
import com.gmweb.routing.MultiTargetPlan.TargetPlan;
import com.gmweb.routing.RoutingContract.Context;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.*;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/** The HTTP adapter of the plan build exposes stable codes only: 400 for shape/resolve rejections, 403 for auth. */
class MultiTargetQueryControllerTest {
  private static final String PATH = "/api/data-platform/read/7/multi-target/plan";
  private static final String BODY = "{\"targets\":[],\"fields\":[\"player_id\"],\"filters\":[],\"sort\":[],\"limit\":20}";

  private MultiTargetPlanner planner;
  private MockMvc mvc;

  @BeforeEach void setUp() {
    planner = mock(MultiTargetPlanner.class);
    mvc = MockMvcBuilders.standaloneSetup(
        new MultiTargetQueryController(planner, mock(MultiTargetDescriber.class),
            mock(MultiTargetReadRunner.class))).build();
  }

  @Test void requestShapeRejectionIsStable400WithFixedMessage() throws Exception {
    when(planner.plan(any())).thenThrow(MultiTargetRejection.of(
        MultiTargetRejection.Code.REQUEST_INVALID, "mtp-1", 0, MultiTargetRejection.NO_TARGET_ORDINAL));

    mvc.perform(post(PATH).contentType(MediaType.APPLICATION_JSON).content(BODY))
        .andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.success").value(false))
        .andExpect(jsonPath("$.message").value("多目标请求不完整或超出上限"))
        .andExpect(jsonPath("$.error.code").value("MULTI_TARGET_REQUEST_INVALID"))
        .andExpect(jsonPath("$.error.details").value("多目标请求不完整或超出上限"));
  }

  @Test void duplicateSourceRejectionIsStable400() throws Exception {
    when(planner.plan(any())).thenThrow(MultiTargetRejection.of(
        MultiTargetRejection.Code.DUPLICATE_SOURCE, "mtp-2", 2, 1));

    mvc.perform(post(PATH).contentType(MediaType.APPLICATION_JSON).content(BODY))
        .andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.error.code").value("MULTI_TARGET_DUPLICATE_SOURCE"))
        .andExpect(jsonPath("$.message").value("所选目标重复扫描同一数据范围"));
  }

  @Test void missingGrantRejectionIsStable403() throws Exception {
    when(planner.plan(any())).thenThrow(MultiTargetRejection.of(
        MultiTargetRejection.Code.FORBIDDEN, "mtp-3", 2, 1));

    mvc.perform(post(PATH).contentType(MediaType.APPLICATION_JSON).content(BODY))
        .andExpect(status().isForbidden())
        .andExpect(jsonPath("$.error.code").value("MULTI_TARGET_FORBIDDEN"))
        .andExpect(jsonPath("$.message").value("当前账号没有所选目标的读取授权"));
  }

  @Test void planResponseCarriesNoPhysicalObjectOrPolicyDetail() throws Exception {
    FrozenVersions versions = new FrozenVersions(7L, 1L, 2L, 50L);
    TargetPlan target = new TargetPlan(0, "t0:route=100,binding=200", 100L, 200L, new Context(1L, "r", "c", 10L),
        "gamedb", "player_s200", List.<Filter>of(), versions, "policy-stamp", "MYSQL",
        new Dependency(100L, 200L, 50L, versions, "policy-stamp", true), null);
    Plan plan = new Plan("mtp-4", 7L, "players", "Players", MultiTargetPlan.STATE_PLANNED,
        MultiTargetPlan.COMPLETENESS_ALL_REQUIRED_FAIL_CLOSED,
        new QuerySnapshot(List.of("player_id"), List.of(), List.of(), 20), List.of(target), "digest", Instant.now());
    when(planner.plan(any())).thenReturn(plan);

    String body = mvc.perform(post(PATH).contentType(MediaType.APPLICATION_JSON).content(BODY))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data.planId").value("mtp-4"))
        .andExpect(jsonPath("$.data.targetCount").value(1))
        .andExpect(jsonPath("$.data.targets[0].ordinal").value(0))
        .andReturn().getResponse().getContentAsString();

    assertThat(body).doesNotContain("gamedb", "player_s200", "policy-stamp", "enforcedFilters", "namespace");
  }

  @Nested class Describe {
    private final MultiTargetDescriber describer = mock(MultiTargetDescriber.class);
    private final MockMvc describeMvc =
        MockMvcBuilders.standaloneSetup(new MultiTargetQueryController(planner, describer,
            mock(MultiTargetReadRunner.class))).build();
    private static final String DESCRIBE_PATH = "/api/data-platform/read/7/multi-target/describe";
    private static final String DESCRIBE_BODY = "{\"targets\":[],\"fields\":[\"player_id\"],\"filters\":[],"
        + "\"sort\":[],\"limit\":20,\"mode\":\"UNORDERED\",\"dedup\":\"NONE\"}";

    @Test void describeResponseIsTheRestrictedSummaryWithoutPhysicalNames() throws Exception {
      ColumnEvidence evidence = new ColumnEvidence(0, "player_id", "player_id", ValueType.INTEGER, null, false,
          true, Instant.parse("2026-09-30T00:00:00Z"), 50L);
      TargetEvidence target = new TargetEvidence(0, TargetState.DESCRIBED, 1, 0, List.of(evidence),
          List.of("player_id", "server_id"), List.of("player_id"));
      when(describer.describe(any(), any(), any())).thenReturn(new MultiTargetDescribeResult("mtp-9",
          MultiTargetContract.ReadMode.UNORDERED, MultiTargetContract.DedupMode.NONE, PlanState.DESCRIBED, 1, 512,
          List.of(target), List.of("player_id", "__gm_target")));

      String body = describeMvc.perform(post(DESCRIBE_PATH).contentType(MediaType.APPLICATION_JSON).content(DESCRIBE_BODY))
          .andExpect(status().isOk())
          .andExpect(jsonPath("$.data.planId").value("mtp-9"))
          .andExpect(jsonPath("$.data.planState").value("DESCRIBED"))
          .andExpect(jsonPath("$.data.fieldsCalls").value(1))
          .andExpect(jsonPath("$.data.targets[0].columns[0].logicalName").value("player_id"))
          .andExpect(jsonPath("$.data.targets[0].columns[0].valueType").value("INTEGER"))
          .andReturn().getResponse().getContentAsString();

      assertThat(body).doesNotContain("gamedb", "player_s200", "physicalName", "compileFields",
          "expectedResultFields", "server_id");
    }

    @Test void describeRejectionsMapToTheStable400And403() throws Exception {
      doThrow(MultiTargetRejection.of(MultiTargetRejection.Code.CONTRACT_MISMATCH, "mtp-10", 2, 1))
          .when(describer).describe(any(), any(), any());
      describeMvc.perform(post(DESCRIBE_PATH).contentType(MediaType.APPLICATION_JSON).content(DESCRIBE_BODY))
          .andExpect(status().isBadRequest())
          .andExpect(jsonPath("$.error.code").value("MULTI_TARGET_CONTRACT_MISMATCH"))
          .andExpect(jsonPath("$.message").value("所选目标不能按同一契约读取"));

      doThrow(MultiTargetRejection.of(MultiTargetRejection.Code.FORBIDDEN, "mtp-11", 2, 1))
          .when(describer).describe(any(), any(), any());
      describeMvc.perform(post(DESCRIBE_PATH).contentType(MediaType.APPLICATION_JSON).content(DESCRIBE_BODY))
          .andExpect(status().isForbidden())
          .andExpect(jsonPath("$.error.code").value("MULTI_TARGET_FORBIDDEN"));
    }
  }

  @Nested class Preview {
    private final MultiTargetReadRunner runner = mock(MultiTargetReadRunner.class);
    private final MockMvc previewMvc = MockMvcBuilders.standaloneSetup(
        new MultiTargetQueryController(planner, mock(MultiTargetDescriber.class), runner)).build();
    private static final String PREVIEW_PATH = "/api/data-platform/read/7/multi-target/preview";
    private static final String NEXT_PATH = "/api/data-platform/read/7/multi-target/preview/next";
    private static final String PREVIEW_BODY = "{\"targets\":[],\"fields\":[\"player_id\"],\"filters\":[],"
        + "\"sort\":[],\"limit\":20,\"mode\":\"UNORDERED\",\"dedup\":\"NONE\"}";
    private static final String NEXT_BODY = "{\"token\":\"mtps-1\",\"page\":2}";

    @Test void previewOpenDeliversARestrictedFirstPage() throws Exception {
      Map<String, Object> row = new java.util.LinkedHashMap<>();
      row.put("player_id", 11);
      row.put("__gm_target", 0);
      when(runner.open(any(), any(), any())).thenReturn(new MultiTargetReadResult("mtp-20",
          MultiTargetContract.ReadMode.UNORDERED, MultiTargetContract.DedupMode.NONE,
          MultiTargetReadResult.PLAN_STATE_PREVIEW_FINISHED, 1, 0, 1, 1, 1, 1, 600, 1, 120,
          List.of("player_id", "__gm_target"), List.of(row), true,
          MultiTargetReadResult.COMPLETENESS_BOUNDED_PREVIEW, false, false,
          List.of(new MultiTargetReadResult.TargetReadSummary(0, MultiTargetReadResult.TargetReadState.READ,
              1, 1, 1, true))));

      String body = previewMvc.perform(post(PREVIEW_PATH).contentType(MediaType.APPLICATION_JSON).content(PREVIEW_BODY))
          .andExpect(status().isOk())
          .andExpect(jsonPath("$.data.planId").value("mtp-20"))
          .andExpect(jsonPath("$.data.planState").value("PREVIEW_FINISHED"))
          .andExpect(jsonPath("$.data.hasMore").value(true))
          .andExpect(jsonPath("$.data.completeness").value("BOUNDED_PREVIEW"))
          .andExpect(jsonPath("$.data.exportable").value(false))
          .andExpect(jsonPath("$.data.continuationSupported").value(false))
          .andExpect(jsonPath("$.data.rows[0].__gm_target").value(0))
          .andExpect(jsonPath("$.data.rows[0].player_id").value(11))
          .andReturn().getResponse().getContentAsString();

      assertThat(body).doesNotContain("gamedb", "player_s200", "namespace", "object");
    }

    @Test void nextEndpointDeliversTheRequestedPageAndMapsContinuationRejections() throws Exception {
      Map<String, Object> row = new java.util.LinkedHashMap<>();
      row.put("player_id", 12);
      row.put("__gm_target", 0);
      when(runner.nextPage(7L, "mtps-1", 2)).thenReturn(new MultiTargetReadResult("mtp-20",
          MultiTargetContract.ReadMode.UNORDERED, MultiTargetContract.DedupMode.NONE,
          MultiTargetReadResult.PLAN_STATE_PREVIEW_FINISHED, 1, 0, 2, 2, 2, 2, 900, 2, 240,
          List.of("player_id", "__gm_target"), List.of(row), false,
          MultiTargetReadResult.COMPLETENESS_BOUNDED_PREVIEW, false, true, List.of(), List.of(), 0L, 0L, 0L, 0L,
          null, 2));

      previewMvc.perform(post(NEXT_PATH).contentType(MediaType.APPLICATION_JSON).content(NEXT_BODY))
          .andExpect(status().isOk())
          .andExpect(jsonPath("$.data.planState").value("PREVIEW_FINISHED"))
          .andExpect(jsonPath("$.data.totalOutputRows").value(2))
          .andExpect(jsonPath("$.data.continuation").value(org.hamcrest.Matchers.nullValue()))
          .andExpect(jsonPath("$.data.rows[0].player_id").value(12));

      doThrow(MultiTargetRejection.of(MultiTargetRejection.Code.CONTINUATION_INVALID, "mtp-20", 2,
          MultiTargetRejection.NO_TARGET_ORDINAL)).when(runner).nextPage(7L, "mtps-1", 2);
      previewMvc.perform(post(NEXT_PATH).contentType(MediaType.APPLICATION_JSON).content(NEXT_BODY))
          .andExpect(status().isConflict())
          .andExpect(jsonPath("$.error.code").value("MULTI_TARGET_CONTINUATION_INVALID"))
          .andExpect(jsonPath("$.message").value("多目标连续预览计划不存在、已结束或页序无效"));

      doThrow(MultiTargetRejection.of(MultiTargetRejection.Code.FORBIDDEN, "mtp-20", 2,
          MultiTargetRejection.NO_TARGET_ORDINAL)).when(runner).nextPage(7L, "mtps-1", 2);
      previewMvc.perform(post(NEXT_PATH).contentType(MediaType.APPLICATION_JSON).content(NEXT_BODY))
          .andExpect(status().isForbidden())
          .andExpect(jsonPath("$.error.code").value("MULTI_TARGET_FORBIDDEN"));
    }

    @Test void nextForwardsThePathDatasetIdAndPinsTheForeignPathRefusal() throws Exception {
      // The path id is forwarded verbatim (the stub only matches with 999) and a token presented on a foreign
      // dataset path is the stable 409 continuation code with its fixed body.
      doThrow(MultiTargetRejection.of(MultiTargetRejection.Code.CONTINUATION_INVALID, "mtp-20", 2,
          MultiTargetRejection.NO_TARGET_ORDINAL)).when(runner).nextPage(999L, "mtps-1", 2);
      previewMvc.perform(post("/api/data-platform/read/999/multi-target/preview/next")
              .contentType(MediaType.APPLICATION_JSON).content(NEXT_BODY))
          .andExpect(status().isConflict())
          .andExpect(jsonPath("$.error.code").value("MULTI_TARGET_CONTINUATION_INVALID"))
          .andExpect(jsonPath("$.message").value("多目标连续预览计划不存在、已结束或页序无效"));
    }

    @Test void previewRejectionKeepsTheStableCodeAnd403ForForbidden() throws Exception {
      doThrow(MultiTargetRejection.of(MultiTargetRejection.Code.SOURCE_FAILED, "mtp-21", 2, 1))
          .when(runner).open(any(), any(), any());
      previewMvc.perform(post(PREVIEW_PATH).contentType(MediaType.APPLICATION_JSON).content(PREVIEW_BODY))
          .andExpect(status().isBadRequest())
          .andExpect(jsonPath("$.error.code").value("MULTI_TARGET_SOURCE_FAILED"))
          .andExpect(jsonPath("$.message").value("其中一个目标读取失败，结果不完整"));

      doThrow(MultiTargetRejection.of(MultiTargetRejection.Code.REVOKED, "mtp-22", 2, 1))
          .when(runner).open(any(), any(), any());
      previewMvc.perform(post(PREVIEW_PATH).contentType(MediaType.APPLICATION_JSON).content(PREVIEW_BODY))
          .andExpect(status().isBadRequest())
          .andExpect(jsonPath("$.error.code").value("MULTI_TARGET_REVOKED"));
    }
  }
}
