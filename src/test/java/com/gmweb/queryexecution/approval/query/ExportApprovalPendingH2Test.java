package com.gmweb.queryexecution.approval.query;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.gmweb.security.TenantContext;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.security.access.AccessDeniedException;

/**
 * 待决列表的 H2 定向组（H20-EXPORT-APPROVAL-HTTP-QUERY-SERVICE / R1）。
 *
 * <p>逐条对应实现要求 2、9：租户/状态/审批轴/owner<>actor/游标/可选 game 过滤、{@code id ASC}、
 * {@code limit+1} 与 hasMore/nextAfterId、空页、DB 时钟 pendingExpired 与 NULL 期限、缺失事实与
 * 不可用摘要仍列出、完整 64 位指纹，以及非法分页参数与缺权限拒绝。
 */
class ExportApprovalPendingH2Test extends AbstractApprovalQueryH2Test {

  @BeforeEach
  void grantApproverScope() {
    grant(exportApprove);
    assign(tenantScope);
    signIn();
  }

  @Test
  void filtersTenantStatusApprovalAndOwner() {
    long game = activeGame(tenant);
    long first = pendingJob(OWNER, game);
    long second = pendingJob("owner-b", game);
    pendingJob(ACTOR, game); // owner<>actor
    insertJob(
        tenant, game, OWNER, "QUEUED", "NOT_REQUIRED", null, FINGERPRINT, RULES_VERSION, 5000L,
        4_000_000L, "CSV", validSummary(), specJson());
    insertJob(
        tenant, game, OWNER, "SUCCEEDED", "PENDING", null, FINGERPRINT, RULES_VERSION, 5000L,
        4_000_000L, "CSV", validSummary(), specJson());
    insertJob(
        otherTenant, activeGame(otherTenant), OWNER, "QUEUED", "PENDING",
        Instant.now().plusSeconds(3600), FINGERPRINT, RULES_VERSION, 5000L, 4_000_000L, "CSV",
        validSummary(), specJson());

    PendingApprovalPage page = query.pending(null, null, null);

    assertThat(page.items()).extracting(PendingApprovalView::id).containsExactly(first, second);
    assertThat(page.hasMore()).isFalse();
    assertThat(page.nextAfterId()).isNull();
  }

  @Test
  void selectedGameIsAFilterNotAnAuthorizationWidening() {
    long gameA = activeGame(tenant);
    long gameB = activeGame(tenant);
    long onlyA = pendingJob(OWNER, gameA);
    long onlyB = pendingJob("owner-b", gameB);

    assertThat(query.pending(null, null, gameB).items())
        .extracting(PendingApprovalView::id)
        .containsExactly(onlyB);

    TenantContext.setGame(gameA);
    assertThat(query.pending(null, null, null).items())
        .extracting(PendingApprovalView::id)
        .containsExactly(onlyA);

    assertThatThrownBy(() -> query.pending(null, null, 999_999L))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> query.pending(null, null, disabledGame(tenant)))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void limitPlusOneDrivesHasMoreAndCursor() {
    long game = activeGame(tenant);
    long first = pendingJob(OWNER, game);
    long second = pendingJob("owner-b", game);
    long third = pendingJob("owner-c", game);

    PendingApprovalPage one = query.pending(null, 2, null);
    assertThat(one.items()).extracting(PendingApprovalView::id).containsExactly(first, second);
    assertThat(one.hasMore()).isTrue();
    assertThat(one.nextAfterId()).isEqualTo(second);

    PendingApprovalPage two = query.pending(one.nextAfterId(), 2, null);
    assertThat(two.items()).extracting(PendingApprovalView::id).containsExactly(third);
    assertThat(two.hasMore()).isFalse();
    assertThat(two.nextAfterId()).isNull();
  }

  @Test
  void emptyTenantPageHasNoCursor() {
    PendingApprovalPage page = query.pending(null, null, null);

    assertThat(page.items()).isEmpty();
    assertThat(page.hasMore()).isFalse();
    assertThat(page.nextAfterId()).isNull();
  }

  @Test
  void pendingExpiredUsesDatabaseClockAndNullDeadlineNeverExpires() {
    long game = activeGame(tenant);
    long expired =
        insertJob(
            tenant, game, OWNER, "QUEUED", "PENDING", Instant.now().minusSeconds(60), FINGERPRINT,
            RULES_VERSION, 5000L, 4_000_000L, "CSV", validSummary(), specJson());
    long noDeadline =
        insertJob(
            tenant, game, OWNER, "QUEUED", "PENDING", null, FINGERPRINT, RULES_VERSION, 5000L,
            4_000_000L, "CSV", validSummary(), specJson());
    long future =
        insertJob(
            tenant, game, OWNER, "QUEUED", "PENDING", Instant.now().plusSeconds(3600), FINGERPRINT,
            RULES_VERSION, 5000L, 4_000_000L, "CSV", validSummary(), specJson());

    Map<Long, Boolean> expiredById =
        query.pending(null, null, null).items().stream()
            .collect(
                Collectors.toMap(
                    PendingApprovalView::id, PendingApprovalView::pendingExpired));

    assertThat(expiredById).containsEntry(expired, true).containsEntry(noDeadline, false);
    assertThat(expiredById).containsEntry(future, false);
  }

  @Test
  void incompleteFactsAndUnavailableSummaryStayListedWithFullFingerprint() {
    long game = activeGame(tenant);
    pendingJob(OWNER, game);
    insertJob(
        tenant, game, "owner-b", "QUEUED", "PENDING", Instant.now().plusSeconds(3600), null, null,
        null, null, null, null, specJson());

    List<PendingApprovalView> items = query.pending(null, null, null).items();

    assertThat(items).hasSize(2);
    PendingApprovalView healthy = items.get(0);
    assertThat(healthy.approvalFingerprint()).isEqualTo(FINGERPRINT).hasSize(64);
    assertThat(healthy.factsComplete()).isTrue();
    assertThat(healthy.summaryStatus()).isEqualTo(SummaryStatus.AVAILABLE);

    PendingApprovalView incomplete = items.get(1);
    assertThat(incomplete.approvalFingerprint()).isNull();
    assertThat(incomplete.factsComplete()).isFalse();
    assertThat(incomplete.factsWarnings())
        .containsExactly(
            FactsWarning.RULES_VERSION_MISSING,
            FactsWarning.BUDGET_MISSING,
            FactsWarning.FORMAT_MISSING);
    assertThat(incomplete.summaryStatus()).isEqualTo(SummaryStatus.UNAVAILABLE);
    assertThat(incomplete.summary()).isNull();
  }

  @Test
  void nonNullBlankSummaryIsCorruptInPendingList() {
    long game = activeGame(tenant);
    long job =
        insertJob(
            tenant, game, OWNER, "QUEUED", "PENDING", Instant.now().plusSeconds(3600), FINGERPRINT,
            RULES_VERSION, 5000L, 4_000_000L, "CSV", "   ", specJson());

    PendingApprovalView item =
        query.pending(null, null, null).items().stream()
            .filter(view -> view.id() == job)
            .findFirst()
            .orElseThrow();

    assertThat(item.summaryStatus()).isEqualTo(SummaryStatus.CORRUPT);
    assertThat(item.summary()).isNull();
  }

  @Test
  void nullFormatIsTheOnlyMissingFactInPendingList() {
    long game = activeGame(tenant);
    long job =
        insertJob(
            tenant, game, OWNER, "QUEUED", "PENDING", Instant.now().plusSeconds(3600), FINGERPRINT,
            RULES_VERSION, 5000L, 4_000_000L, null, validSummary(), specJson());

    PendingApprovalView item =
        query.pending(null, null, null).items().stream()
            .filter(view -> view.id() == job)
            .findFirst()
            .orElseThrow();

    assertThat(item.format()).isNull();
    assertThat(item.factsComplete()).isFalse();
    assertThat(item.factsWarnings()).containsExactly(FactsWarning.FORMAT_MISSING);
  }

  @Test
  void invalidPagingParametersAreRejected() {
    assertThatThrownBy(() -> query.pending(null, 0, null))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> query.pending(null, 101, null))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> query.pending(-1L, null, null))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void pendingRequiresApprovePermission() {
    rolePermissions.deleteAllInBatch();
    signIn();

    assertThatThrownBy(() -> query.pending(null, null, null))
        .isInstanceOf(AccessDeniedException.class);
  }
}
