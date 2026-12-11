package com.gmweb.queryexecution.approval.query;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.gmweb.security.JwtService;
import java.time.Instant;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.test.web.servlet.MockMvc;

/**
 * 审批只读 HTTP 路由的 MockMvc/H2 定向组（H20-EXPORT-APPROVAL-HTTP-READ-API / R1）。
 *
 * <p>真实过滤器链（JWT → 租户/选择解析 → URL 认证）、真实方法级授权、真实只读查询服务与 H2
 * 行；只断言两个只读端点、其错误映射以及既有 jobs/cancel/content 路由未被放宽。
 */
@AutoConfigureMockMvc
class DatasetApprovalControllerMockMvcTest extends AbstractApprovalQueryH2Test {

  private static final String BASE = "/api/data-platform";
  private static final String AUTH = "Authorization";
  private static final String TRACE = "X-Trace-Id";

  @Autowired MockMvc mvc;
  @Autowired JwtService jwt;

  private String token;

  @BeforeEach
  void issueActorToken() {
    token =
        "Bearer "
            + jwt.issue(users.findByUsernameAndTenantId(ACTOR, tenant).orElseThrow());
  }

  @Test
  void ownerDetailKeepsExistingAccessAndReturnsApprovalView() throws Exception {
    long game = activeGame(tenant);
    long job = pendingJob(ACTOR, game);
    grant(queryRead);
    assign(tenantScope);

    String body =
        mvc.perform(get(BASE + "/jobs/{id}", job).header(AUTH, token))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.success").value(true))
            .andExpect(jsonPath("$.message").value("OK"))
            .andExpect(jsonPath("$.traceId").isNotEmpty())
            .andExpect(jsonPath("$.error").doesNotExist())
            .andExpect(jsonPath("$.data.id").value(job))
            .andExpect(jsonPath("$.data.owner").value(ACTOR))
            .andExpect(jsonPath("$.data.gameId").value(game))
            .andExpect(jsonPath("$.data.approval.state").value("PENDING"))
            .andExpect(jsonPath("$.data.approval.fingerprint").value(FINGERPRINT))
            .andExpect(jsonPath("$.data.approval.valuesVisible").value(true))
            .andExpect(jsonPath("$.data.approval.valueScope").value("TENANT"))
            .andExpect(jsonPath("$.data.approval.query.filters[0].value").value(SENTINEL))
            .andExpect(jsonPath("$.data.approval.query.filters[1].candidates[0]").value(101))
            .andReturn()
            .getResponse()
            .getContentAsString();

    assertThat(body).contains(SENTINEL).doesNotContain("specJson", "approvalSummaryJson");
  }

  @Test
  void approverWithOnlyApprovePermissionReadsDetailAndPending() throws Exception {
    long game = activeGame(tenant);
    long job = pendingJob(OWNER, game);
    grant(exportApprove);
    assign(tenantScope);

    mvc.perform(get(BASE + "/jobs/{id}", job).header(AUTH, token))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data.owner").value(OWNER))
        .andExpect(jsonPath("$.data.approval.valuesVisible").value(true))
        .andExpect(jsonPath("$.data.approval.valueScope").value("TENANT"))
        .andExpect(jsonPath("$.data.approval.query.filters[0].value").value(SENTINEL));

    mvc.perform(get(BASE + "/approvals/pending").header(AUTH, token))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.success").value(true))
        .andExpect(jsonPath("$.data.items[0].id").value(job))
        .andExpect(jsonPath("$.data.items[0].owner").value(OWNER))
        .andExpect(jsonPath("$.data.items[0].approvalFingerprint").value(FINGERPRINT))
        .andExpect(jsonPath("$.data.hasMore").value(false))
        .andExpect(jsonPath("$.data.nextAfterId").doesNotExist())
        .andExpect(jsonPath("$.data.total").doesNotExist())
        .andExpect(jsonPath("$.data.items[0].filters").doesNotExist())
        .andExpect(jsonPath("$.data.items[0].specJson").doesNotExist());
  }

  @Test
  void uncoveredApproverGetsRedactedValuesWithoutSentinel() throws Exception {
    long game = activeGame(tenant);
    long job = pendingJob(OWNER, game);
    grant(exportApprove);
    assign(scope(tenant, "GAME", "game-" + game));

    String body =
        mvc.perform(get(BASE + "/jobs/{id}", job).header(AUTH, token))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.data.approval.valuesVisible").value(false))
            .andExpect(jsonPath("$.data.approval.valueScope").value("NONE"))
            .andExpect(jsonPath("$.data.approval.valueScopeReason").value("UNMAPPED_SCOPE"))
            .andExpect(jsonPath("$.data.approval.query.filters[0].value").doesNotExist())
            .andExpect(jsonPath("$.data.approval.query.filters[0].valueRedacted").value(true))
            .andExpect(jsonPath("$.data.approval.query.filters[0].valueLength").value(SENTINEL.length()))
            .andExpect(jsonPath("$.data.approval.query.filters[1].candidates").doesNotExist())
            .andExpect(jsonPath("$.data.approval.query.filters[1].candidateCount").value(3))
            .andReturn()
            .getResponse()
            .getContentAsString();

    assertThat(body).doesNotContain(SENTINEL);
  }

  @Test
  void missingAndCrossTenantDetailsAreIndistinguishable() throws Exception {
    long foreignGame = activeGame(otherTenant);
    long foreign =
        insertJob(
            otherTenant,
            foreignGame,
            OWNER,
            "QUEUED",
            "PENDING",
            Instant.now().plusSeconds(3600),
            FINGERPRINT,
            RULES_VERSION,
            5000L,
            4_000_000L,
            "CSV",
            validSummary(),
            specJson());
    grant(exportApprove);
    assign(tenantScope);

    String missing =
        mvc.perform(
                get(BASE + "/jobs/{id}", 999_999L)
                    .header(AUTH, token)
                    .header(TRACE, "trace-404"))
            .andExpect(status().isNotFound())
            .andExpect(jsonPath("$.success").value(false))
            .andExpect(jsonPath("$.error.code").value("APPROVAL_NOT_FOUND"))
            .andExpect(jsonPath("$.error.details").value("审批任务不存在"))
            .andExpect(jsonPath("$.error.fields.outcome").value("NOT_FOUND"))
            .andReturn()
            .getResponse()
            .getContentAsString();

    String crossTenant =
        mvc.perform(
                get(BASE + "/jobs/{id}", foreign)
                    .header(AUTH, token)
                    .header(TRACE, "trace-404"))
            .andExpect(status().isNotFound())
            .andExpect(jsonPath("$.error.code").value("APPROVAL_NOT_FOUND"))
            .andReturn()
            .getResponse()
            .getContentAsString();

    assertThat(crossTenant).isEqualTo(missing).doesNotContain(String.valueOf(foreign));
  }

  @Test
  void notApplicableAndScopeDisabledUseStableConflictCodes() throws Exception {
    long game = activeGame(tenant);
    grant(exportApprove);
    assign(tenantScope);
    long exempt =
        insertJob(
            tenant,
            game,
            OWNER,
            "QUEUED",
            "NOT_REQUIRED",
            null,
            FINGERPRINT,
            RULES_VERSION,
            5000L,
            4_000_000L,
            "CSV",
            validSummary(),
            specJson());
    long disabled = pendingJob(OWNER, disabledGame(tenant));

    mvc.perform(get(BASE + "/jobs/{id}", exempt).header(AUTH, token))
        .andExpect(status().isConflict())
        .andExpect(jsonPath("$.error.code").value("APPROVAL_NOT_APPLICABLE"))
        .andExpect(jsonPath("$.error.fields.outcome").value("NOT_APPLICABLE"));

    mvc.perform(get(BASE + "/jobs/{id}", disabled).header(AUTH, token))
        .andExpect(status().isConflict())
        .andExpect(jsonPath("$.error.code").value("APPROVAL_SCOPE_DISABLED"))
        .andExpect(jsonPath("$.error.fields.outcome").value("SCOPE_DISABLED"));
  }

  @Test
  void corruptFrozenFactsBecome500WithoutLeakingPayload() throws Exception {
    long game = activeGame(tenant);
    long job =
        insertJob(
            tenant,
            game,
            ACTOR,
            "QUEUED",
            "PENDING",
            Instant.now().plusSeconds(3600),
            FINGERPRINT,
            RULES_VERSION,
            5000L,
            4_000_000L,
            "CSV",
            validSummary(),
            "{\"datasetId\":9,");
    grant(queryRead);
    assign(tenantScope);

    String body =
        mvc.perform(get(BASE + "/jobs/{id}", job).header(AUTH, token))
            .andExpect(status().isInternalServerError())
            .andExpect(jsonPath("$.success").value(false))
            .andExpect(jsonPath("$.error.code").value("APPROVAL_FACTS_CORRUPT"))
            .andExpect(jsonPath("$.error.details").value("任务冻结事实无法读取"))
            .andExpect(jsonPath("$.error.fields.outcome").value("FACTS_CORRUPT"))
            .andReturn()
            .getResponse()
            .getContentAsString();

    assertThat(body).doesNotContain("datasetId", "JsonParse", "at com.gmweb");
  }

  @Test
  void malformedPathAndQueryParametersAre400Not500() throws Exception {
    grant(exportApprove);
    assign(tenantScope);

    mvc.perform(get(BASE + "/jobs/not-a-number").header(AUTH, token))
        .andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.error.code").value("VALIDATION_ERROR"));

    mvc.perform(get(BASE + "/approvals/pending").param("limit", "abc").header(AUTH, token))
        .andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.error.code").value("VALIDATION_ERROR"));

    mvc.perform(get(BASE + "/approvals/pending").param("limit", "0").header(AUTH, token))
        .andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.error.code").value("VALIDATION_ERROR"));

    mvc.perform(get(BASE + "/approvals/pending").param("afterId", "-1").header(AUTH, token))
        .andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.error.code").value("VALIDATION_ERROR"));
  }

  @Test
  void unauthenticatedIs401AndMissingPermissionIs403() throws Exception {
    long game = activeGame(tenant);
    long job = pendingJob(OWNER, game);

    mvc.perform(get(BASE + "/jobs/{id}", job)).andExpect(status().isUnauthorized());
    mvc.perform(get(BASE + "/approvals/pending")).andExpect(status().isUnauthorized());

    mvc.perform(get(BASE + "/jobs/{id}", job).header(AUTH, token))
        .andExpect(status().isForbidden())
        .andExpect(jsonPath("$.error.code").value("FORBIDDEN"));

    mvc.perform(get(BASE + "/approvals/pending").header(AUTH, token))
        .andExpect(status().isForbidden())
        .andExpect(jsonPath("$.error.code").value("FORBIDDEN"));
  }

  @Test
  void pendingIsOrderedBoundedAndExcludesOwner() throws Exception {
    long game = activeGame(tenant);
    long first = pendingJob(OWNER, game);
    pendingJob(ACTOR, game); // 自己的行必须被 owner<>actor 排除
    long second = pendingJob(OWNER, game);
    long third = pendingJob(OWNER, game);
    grant(exportApprove);
    assign(tenantScope);

    mvc.perform(get(BASE + "/approvals/pending").param("limit", "2").header(AUTH, token))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data.items.length()").value(2))
        .andExpect(jsonPath("$.data.items[0].id").value(first))
        .andExpect(jsonPath("$.data.items[1].id").value(second))
        .andExpect(jsonPath("$.data.hasMore").value(true))
        .andExpect(jsonPath("$.data.nextAfterId").value(second))
        .andExpect(jsonPath("$.data.total").doesNotExist());

    mvc.perform(
            get(BASE + "/approvals/pending")
                .param("afterId", String.valueOf(second))
                .param("limit", "2")
                .header(AUTH, token))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data.items.length()").value(1))
        .andExpect(jsonPath("$.data.items[0].id").value(third))
        .andExpect(jsonPath("$.data.hasMore").value(false))
        .andExpect(jsonPath("$.data.nextAfterId").doesNotExist());
  }

  @Test
  void unknownStoredFormatIsPreservedOnDetail() throws Exception {
    long game = activeGame(tenant);
    long job =
        insertJob(
            tenant,
            game,
            OWNER,
            "QUEUED",
            "PENDING",
            Instant.now().plusSeconds(3600),
            FINGERPRINT,
            RULES_VERSION,
            5000L,
            4_000_000L,
            "LEGACY_FORMAT",
            null,
            specJson());
    grant(exportApprove);
    assign(tenantScope);

    mvc.perform(get(BASE + "/jobs/{id}", job).header(AUTH, token))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data.approval.format").value("LEGACY_FORMAT"))
        .andExpect(jsonPath("$.data.approval.factsComplete").value(true))
        .andExpect(jsonPath("$.data.approval.factsWarnings").isEmpty())
        .andExpect(jsonPath("$.data.approval.formatExecutable").doesNotExist())
        .andExpect(jsonPath("$.data.approval.formatExecutableSource").value("UNKNOWN"));
  }

  @Test
  void unknownStoredFormatIsPreservedOnPending() throws Exception {
    long game = activeGame(tenant);
    long job =
        insertJob(
            tenant,
            game,
            OWNER,
            "QUEUED",
            "PENDING",
            Instant.now().plusSeconds(3600),
            FINGERPRINT,
            RULES_VERSION,
            5000L,
            4_000_000L,
            "LEGACY_FORMAT",
            null,
            specJson());
    grant(exportApprove);
    assign(tenantScope);

    mvc.perform(get(BASE + "/approvals/pending").header(AUTH, token))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data.items[0].id").value(job))
        .andExpect(jsonPath("$.data.items[0].format").value("LEGACY_FORMAT"))
        .andExpect(jsonPath("$.data.items[0].factsComplete").value(true))
        .andExpect(jsonPath("$.data.items[0].factsWarnings").isEmpty());
  }

  @Test
  void pendingGameFilterIsSelectionOnlyAndInvalidSelectionIs400() throws Exception {
    long gameA = activeGame(tenant);
    long gameB = activeGame(tenant);
    long jobA = pendingJob(OWNER, gameA);
    long jobB = pendingJob(OWNER, gameB);
    grant(exportApprove);
    assign(tenantScope);

    mvc.perform(
            get(BASE + "/approvals/pending")
                .param("gameId", String.valueOf(gameA))
                .header(AUTH, token))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data.items.length()").value(1))
        .andExpect(jsonPath("$.data.items[0].id").value(jobA));

    mvc.perform(
            get(BASE + "/approvals/pending")
                .param("gameId", String.valueOf(gameB))
                .header(AUTH, token))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data.items.length()").value(1))
        .andExpect(jsonPath("$.data.items[0].id").value(jobB));

    mvc.perform(get(BASE + "/approvals/pending").header(AUTH, token))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data.items.length()").value(2));

    mvc.perform(
            get(BASE + "/approvals/pending")
                .param("gameId", "999999")
                .header(AUTH, token))
        .andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.error.code").value("VALIDATION_ERROR"));
  }

  @Test
  void ownerDetailWithDisabledGameContextIs400() throws Exception {
    long job = pendingJob(ACTOR, disabledGame(tenant));
    grant(queryRead);
    assign(tenantScope);

    mvc.perform(get(BASE + "/jobs/{id}", job).header(AUTH, token))
        .andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.error.code").value("VALIDATION_ERROR"));
  }

  @Test
  void existingJobRoutesKeepTheirClassLevelPermission() throws Exception {
    long game = activeGame(tenant);
    long job = pendingJob(OWNER, game);
    grant(exportApprove);
    assign(tenantScope);

    mvc.perform(
            get(BASE + "/jobs").param("gameId", String.valueOf(game)).header(AUTH, token))
        .andExpect(status().isForbidden())
        .andExpect(jsonPath("$.error.code").value("FORBIDDEN"));

    mvc.perform(get(BASE + "/jobs/{id}/content", job).header(AUTH, token))
        .andExpect(status().isForbidden())
        .andExpect(jsonPath("$.error.code").value("FORBIDDEN"));

    mvc.perform(post(BASE + "/jobs/{id}/cancel", job).header(AUTH, token))
        .andExpect(status().isForbidden())
        .andExpect(jsonPath("$.error.code").value("FORBIDDEN"));

    // 同一 token 仍可读取审批详情，证明只读路由未被原类级 query:read 拦截。
    mvc.perform(get(BASE + "/jobs/{id}", job).header(AUTH, token))
        .andExpect(status().isOk());
  }
}
