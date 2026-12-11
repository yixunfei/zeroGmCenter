package com.gmweb.queryexecution.approval.query;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowable;

import com.gmweb.datasource.DataContract;
import com.gmweb.queryexecution.approval.ApprovalState;
import com.gmweb.queryexecution.approval.query.ApprovalDetailView.FormatExecutableSource;
import com.gmweb.queryexecution.approval.query.ApprovalDetailView.ValueScope;
import com.gmweb.queryexecution.approval.query.ApprovalQueryException.Reason;
import com.gmweb.security.ApprovalValueScopeReason;
import com.gmweb.security.TenantContext;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.Authentication;

/**
 * 详情分支的 H2 定向组（H20-EXPORT-APPROVAL-HTTP-QUERY-SERVICE / R1）。
 *
 * <p>逐条对应实现要求 1、4、5、6、7、8、10：租户内取行/不存在与跨租户不可区分、owner 与
 * approver 两条授权分支、无覆盖时的值披露与受控原因、specJson 受控损坏、摘要四态与格式回退、
 * 五列完整性、以及“不依赖既有 IllegalArgumentException/IllegalStateException 映射”的类型化结果。
 */
class ExportApprovalQueryDetailH2Test extends AbstractApprovalQueryH2Test {

  @Test
  void ownerSeesFrozenQueryValuesAndApprovalFacts() throws Exception {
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
            specJson());
    grant(queryRead);
    assign(tenantScope);
    signIn();

    JobDetailView view = query.detail(job);

    assertThat(view.id()).isEqualTo(job);
    assertThat(view.owner()).isEqualTo(ACTOR);
    assertThat(view.gameId()).isEqualTo(game);
    assertThat(view.questionId()).isEqualTo(7L);
    assertThat(view.questionVersion()).isEqualTo(3L);

    ApprovalDetailView approval = view.approval();
    assertThat(approval).isNotNull();
    assertThat(approval.state()).isEqualTo(ApprovalState.PENDING);
    assertThat(approval.tenantId()).isEqualTo(tenant);
    assertThat(approval.fingerprint()).isEqualTo(FINGERPRINT);
    assertThat(approval.rulesVersion()).isEqualTo(RULES_VERSION);
    assertThat(approval.format()).isEqualTo("CSV");
    assertThat(approval.formatExecutable()).isTrue();
    assertThat(approval.formatExecutableSource()).isEqualTo(FormatExecutableSource.SUMMARY);
    assertThat(approval.allowedMaxRows()).isEqualTo(5000L);
    assertThat(approval.allowedMaxBytes()).isEqualTo(4_000_000L);
    assertThat(approval.pendingExpired()).isFalse();
    assertThat(approval.decidable()).isTrue();
    assertThat(approval.factsComplete()).isTrue();
    assertThat(approval.factsWarnings()).isEmpty();
    assertThat(approval.valuesVisible()).isTrue();
    assertThat(approval.valueScope()).isEqualTo(ValueScope.TENANT);
    assertThat(approval.valueScopeReason()).isNull();
    assertThat(approval.summaryStatus()).isEqualTo(SummaryStatus.AVAILABLE);
    assertThat(approval.summary()).isNotNull();
    assertThat(approval.query()).isNotNull();
    assertThat(json.writeValueAsString(view)).contains(SENTINEL);
  }

  @Test
  void approverWithoutCoveringScopeCannotReadFilterValues() throws Exception {
    long game = activeGame(tenant);
    long otherGame = activeGame(tenant);
    long job = pendingJob(OWNER, game);
    grant(exportApprove);
    assign(scope(tenant, "GAME", "game-" + game));
    signIn();
    TenantContext.setGame(otherGame); // X-Game 与 job.gameId 不一致不是拒绝理由

    JobDetailView view = query.detail(job);
    ApprovalDetailView approval = view.approval();
    assertThat(approval.valuesVisible()).isFalse();
    assertThat(approval.valueScope()).isEqualTo(ValueScope.NONE);
    assertThat(approval.valueScopeReason()).isEqualTo(ApprovalValueScopeReason.UNMAPPED_SCOPE);

    String payload = json.writeValueAsString(view);
    assertThat(payload).doesNotContain(SENTINEL).doesNotContain("\"candidates\":[101");
    assertThat(payload)
        .contains("\"valueRedacted\":true")
        .contains("\"candidateCount\":3")
        .contains("\"valueLength\":" + SENTINEL.length());

    FrozenQueryView.ScalarFilter status =
        (FrozenQueryView.ScalarFilter) approval.query().filters().get(0);
    assertThat(status.value()).isNull();
    assertThat(status.valueKind()).isEqualTo(DataContract.ValueType.STRING);
    FrozenQueryView.InFilter players =
        (FrozenQueryView.InFilter) approval.query().filters().get(1);
    assertThat(players.candidates()).isNull();
    assertThat(players.candidateCount()).isEqualTo(3);
    assertThat(players.valueKind()).isEqualTo(DataContract.ValueType.INTEGER);
  }

  @Test
  void approverWithTenantWildcardSeesValuesRegardlessOfSelectedGame() throws Exception {
    long game = activeGame(tenant);
    long job = pendingJob(OWNER, game);
    grant(exportApprove);
    assign(tenantScope);
    signIn();
    TenantContext.setGame(999_999L); // 仅选择上下文；approver 不按 X-Game 授权

    JobDetailView view = query.detail(job);
    ApprovalDetailView approval = view.approval();
    assertThat(approval.valuesVisible()).isTrue();
    assertThat(approval.valueScope()).isEqualTo(ValueScope.TENANT);
    assertThat(approval.valueScopeReason()).isNull();
    assertThat(json.writeValueAsString(view)).contains(SENTINEL);
    assertThat(authorization.hasScopedPermission(authentication(), "export:approve", "TENANT", "*"))
        .isTrue();
  }

  @Test
  void ownerWithoutQueryReadIsForbidden() {
    long job = pendingJob(ACTOR, activeGame(tenant));
    signIn();

    assertThatThrownBy(() -> query.detail(job)).isInstanceOf(AccessDeniedException.class);
  }

  @Test
  void approverWithoutApprovePermissionIsForbidden() {
    long job = pendingJob(OWNER, activeGame(tenant));
    signIn();

    assertThatThrownBy(() -> query.detail(job)).isInstanceOf(AccessDeniedException.class);
  }

  @Test
  void approverGetsNotApplicableOutsideApprovalChain() {
    long game = activeGame(tenant);
    grant(exportApprove);
    assign(tenantScope);
    signIn();
    long noAxis =
        insertJob(tenant, game, OWNER, "QUEUED", null, null, null, null, null, null, null, null, specJson());
    long exempt =
        insertJob(
            tenant, game, OWNER, "QUEUED", "NOT_REQUIRED", null, FINGERPRINT, RULES_VERSION,
            5000L, 4_000_000L, "CSV", validSummary(), specJson());

    assertThat(failureOf(noAxis).reason()).isEqualTo(Reason.NOT_APPLICABLE);
    assertThat(failureOf(exempt).reason()).isEqualTo(Reason.NOT_APPLICABLE);
  }

  @Test
  void approverGetsScopeDisabledWhenGameMissingOrDisabled() {
    grant(exportApprove);
    assign(tenantScope);
    signIn();

    assertThat(failureOf(pendingJob(OWNER, disabledGame(tenant))).reason())
        .isEqualTo(Reason.SCOPE_DISABLED);
    assertThat(failureOf(pendingJob(OWNER, 999_999L)).reason())
        .isEqualTo(Reason.SCOPE_DISABLED);
  }

  @Test
  void missingAndCrossTenantIdsAreIndistinguishable() {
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
    grant(queryRead);
    assign(tenantScope);
    signIn();

    ApprovalQueryException missing = failureOf(999_999L);
    ApprovalQueryException crossTenant = failureOf(foreign);
    assertThat(missing.reason()).isEqualTo(Reason.NOT_FOUND);
    assertThat(crossTenant.reason()).isEqualTo(Reason.NOT_FOUND);
    assertThat(crossTenant.getMessage()).isEqualTo(missing.getMessage());
    assertThat(crossTenant.getMessage()).doesNotContain(String.valueOf(foreign));

    // 无任何权限的 actor 也拿不到 403（不泄露存在性）
    rolePermissions.deleteAllInBatch();
    TenantContext.clear();
    signIn();
    assertThat(failureOf(foreign).reason()).isEqualTo(Reason.NOT_FOUND);
  }

  @Test
  void ownerSeesHistoricalRowWithoutApprovalBlock() {
    long job =
        insertJob(
            tenant, activeGame(tenant), ACTOR, "SUCCEEDED", null, null, null, null, null, null,
            null, null, specJson());
    grant(queryRead);
    assign(tenantScope);
    signIn();

    JobDetailView view = query.detail(job);
    assertThat(view.status()).isEqualTo("SUCCEEDED");
    assertThat(view.approval()).isNull();
  }

  @Test
  void ownerKeepsExistingGameContextSemantics() {
    long job = pendingJob(ACTOR, disabledGame(tenant));
    grant(queryRead);
    assign(tenantScope);
    signIn();

    assertThatThrownBy(() -> query.detail(job)).isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void corruptSpecJsonBecomesControlledFactsCorrupt() {
    long game = activeGame(tenant);
    grant(queryRead);
    assign(tenantScope);
    signIn();
    long broken =
        insertJob(
            tenant, game, ACTOR, "QUEUED", "PENDING", Instant.now().plusSeconds(3600), FINGERPRINT,
            RULES_VERSION, 5000L, 4_000_000L, "CSV", validSummary(), "{\"datasetId\":9,");
    long unknownField =
        insertJob(
            tenant, game, ACTOR, "QUEUED", "PENDING", Instant.now().plusSeconds(3600), FINGERPRINT,
            RULES_VERSION, 5000L, 4_000_000L, "CSV", validSummary(),
            specJson().replaceFirst("\\}$", ",\"unexpected\":1}"));

    ApprovalQueryException failure = failureOf(broken);
    assertThat(failure.reason()).isEqualTo(Reason.FACTS_CORRUPT);
    assertThat(failure.getMessage()).doesNotContain("datasetId").doesNotContain("{");
    assertThat(failureOf(unknownField).reason()).isEqualTo(Reason.FACTS_CORRUPT);
  }

  @Test
  void nestedProjectionFailuresBecomeControlledFactsCorrupt() {
    long game = activeGame(tenant);
    grant(queryRead);
    assign(tenantScope);
    signIn();
    Instant until = Instant.now().plusSeconds(3600);
    String validFilters = "[{\"field\":\"status\",\"operator\":\"EQ\",\"value\":\"x\"}]";
    String validSort = "[{\"field\":\"player_id\",\"descending\":false}]";

    long nullFilter =
        insertJob(
            tenant, game, ACTOR, "QUEUED", "PENDING", until, FINGERPRINT, RULES_VERSION, 5000L,
            4_000_000L, "CSV", validSummary(), specJsonWith("[null]", validSort, "{}"));
    long nullSort =
        insertJob(
            tenant, game, ACTOR, "QUEUED", "PENDING", until, FINGERPRINT, RULES_VERSION, 5000L,
            4_000_000L, "CSV", validSummary(), specJsonWith(validFilters, "[null]", "{}"));
    long nullVersion =
        insertJob(
            tenant, game, ACTOR, "QUEUED", "PENDING", until, FINGERPRINT, RULES_VERSION, 5000L,
            4_000_000L, "CSV", validSummary(),
            specJsonWith(validFilters, validSort, "{\"dataset\":null}"));

    for (long job : List.of(nullFilter, nullSort, nullVersion)) {
      ApprovalQueryException failure = failureOf(job);
      assertThat(failure.reason()).isEqualTo(Reason.FACTS_CORRUPT);
      assertThat(failure.getMessage()).isEqualTo("任务冻结事实无法读取");
    }
  }

  @Test
  void nonNullBlankSummaryIsCorruptNotUnavailable() {
    long game = activeGame(tenant);
    grant(queryRead);
    assign(tenantScope);
    signIn();
    Instant until = Instant.now().plusSeconds(3600);

    for (String persisted : List.of("", "   \t")) {
      long job =
          insertJob(
              tenant, game, ACTOR, "QUEUED", "PENDING", until, FINGERPRINT, RULES_VERSION, 5000L,
              4_000_000L, "CSV", persisted, specJson());
      assertThat(
              jdbc.queryForObject(
                  "SELECT approval_summary_json FROM dataset_execution_jobs WHERE id=?",
                  String.class,
                  job))
          .isNotNull();

      ApprovalDetailView approval = query.detail(job).approval();
      assertThat(approval.summaryStatus()).isEqualTo(SummaryStatus.CORRUPT);
      assertThat(approval.summary()).isNull();
      assertThat(approval.formatExecutable()).isTrue();
      assertThat(approval.formatExecutableSource()).isEqualTo(FormatExecutableSource.CAPABILITY);
    }
  }

  @Test
  void summaryStatesDegradeDisplayAndFormatFallsBackToCapability() {
    long game = activeGame(tenant);
    grant(queryRead);
    assign(tenantScope);
    signIn();
    Instant until = Instant.now().plusSeconds(3600);

    ApprovalDetailView unavailable =
        query
            .detail(
                insertJob(
                    tenant, game, ACTOR, "QUEUED", "PENDING", until, FINGERPRINT, RULES_VERSION,
                    5000L, 4_000_000L, "CSV", null, specJson()))
            .approval();
    assertThat(unavailable.summaryStatus()).isEqualTo(SummaryStatus.UNAVAILABLE);
    assertThat(unavailable.summary()).isNull();
    assertThat(unavailable.formatExecutable()).isTrue();
    assertThat(unavailable.formatExecutableSource()).isEqualTo(FormatExecutableSource.CAPABILITY);

    ApprovalDetailView corrupt =
        query
            .detail(
                insertJob(
                    tenant, game, ACTOR, "QUEUED", "PENDING", until, FINGERPRINT, RULES_VERSION,
                    5000L, 4_000_000L, "CSV", "{", specJson()))
            .approval();
    assertThat(corrupt.summaryStatus()).isEqualTo(SummaryStatus.CORRUPT);
    assertThat(corrupt.summary()).isNull();

    ApprovalDetailView unsupported =
        query
            .detail(
                insertJob(
                    tenant, game, ACTOR, "QUEUED", "PENDING", until, FINGERPRINT, RULES_VERSION,
                    5000L, 4_000_000L, "JSON", "{\"schema\":\"approval-summary-v9\"}", specJson()))
            .approval();
    assertThat(unsupported.summaryStatus()).isEqualTo(SummaryStatus.UNSUPPORTED);
    assertThat(unsupported.formatExecutable()).isTrue();
    assertThat(unsupported.formatExecutableSource()).isEqualTo(FormatExecutableSource.CAPABILITY);

    ApprovalDetailView noFormat =
        query
            .detail(
                insertJob(
                    tenant, game, ACTOR, "QUEUED", "PENDING", until, FINGERPRINT, RULES_VERSION,
                    5000L, 4_000_000L, null, null, specJson()))
            .approval();
    assertThat(noFormat.format()).isNull();
    assertThat(noFormat.formatExecutable()).isNull();
    assertThat(noFormat.formatExecutableSource()).isEqualTo(FormatExecutableSource.UNKNOWN);
    assertThat(noFormat.factsComplete()).isFalse();
    assertThat(noFormat.factsWarnings()).containsExactly(FactsWarning.FORMAT_MISSING);
  }

  @Test
  void scopeReasonsDistinguishMissingUnmappedAndUncovered() {
    grant(exportApprove);
    Authentication actor = authentication();

    assertThat(authorization.resolveScopedPermission(actor, "export:approve", "TENANT", "*").reason())
        .isEqualTo(ApprovalValueScopeReason.NO_ASSIGNMENT);

    assign(scope(tenant, "GAME", "g-1"));
    assertThat(authorization.resolveScopedPermission(actor, "export:approve", "TENANT", "*").reason())
        .isEqualTo(ApprovalValueScopeReason.UNMAPPED_SCOPE);
    assertThat(authorization.hasScopedPermission(actor, "export:approve", "TENANT", "*")).isFalse();

    assignments.deleteAllInBatch();
    jdbc.update("UPDATE resource_scopes SET enabled=false WHERE id=?", tenantScope);
    assign(tenantScope);
    assertThat(authorization.resolveScopedPermission(actor, "export:approve", "TENANT", "*").reason())
        .isEqualTo(ApprovalValueScopeReason.NO_COVERING_SCOPE);
  }

  @Test
  void unknownStoredFormatIsPreservedInDetail() {
    long game = activeGame(tenant);
    grant(exportApprove);
    assign(tenantScope);
    signIn();
    long job =
        insertJob(
            tenant, game, OWNER, "QUEUED", "PENDING", Instant.now().plusSeconds(3600), FINGERPRINT,
            RULES_VERSION, 5000L, 4_000_000L, "LEGACY_FORMAT", null, specJson());

    ApprovalDetailView approval = query.detail(job).approval();

    assertThat(approval.format()).isEqualTo("LEGACY_FORMAT");
    assertThat(approval.factsComplete()).isTrue();
    assertThat(approval.factsWarnings()).isEmpty();
    assertThat(approval.formatExecutable()).isNull();
    assertThat(approval.formatExecutableSource()).isEqualTo(FormatExecutableSource.UNKNOWN);
  }

  private String specJsonWith(String filters, String sort, String versions) {
    return "{\"datasetId\":9,\"definition\":{\"context\":null,\"fields\":[\"player_id\"],"
        + "\"filters\":"
        + filters
        + ",\"sort\":"
        + sort
        + ",\"limit\":100},\"stamp\":{\"datasetId\":9,\"routeId\":11,\"bindingId\":13,"
        + "\"connectionId\":17,\"versions\":"
        + versions
        + "}}";
  }

  private ApprovalQueryException failureOf(long jobId) {
    Throwable thrown = catchThrowable(() -> query.detail(jobId));
    assertThat(thrown).isInstanceOf(ApprovalQueryException.class);
    return (ApprovalQueryException) thrown;
  }
}
