package com.gmweb.queryexecution.approval.query;

import com.gmweb.model.Game;
import com.gmweb.queryexecution.DatasetJob;
import com.gmweb.queryexecution.DatasetJobApprovalSql;
import com.gmweb.queryexecution.DatasetJobRepository;
import com.gmweb.queryexecution.ExecutionContract;
import com.gmweb.queryexecution.approval.ApprovalState;
import com.gmweb.queryexecution.approval.ExportFormat;
import com.gmweb.queryexecution.approval.query.ApprovalDetailView.FormatExecutableSource;
import com.gmweb.queryexecution.approval.query.ApprovalDetailView.ValueScope;
import com.gmweb.queryexecution.approval.query.ApprovalQueryException.Reason;
import com.gmweb.repo.GameRepository;
import com.gmweb.routing.RoutingContextService;
import com.gmweb.routing.RoutingJson;
import com.gmweb.security.ApprovalValueScope;
import com.gmweb.security.ApprovalValueScopeReason;
import com.gmweb.security.AuthorizationService;
import com.gmweb.security.ScopedPermissionOutcome;
import com.gmweb.security.TenantContext;
import java.time.Instant;
import java.util.List;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 审批详情 / 待决列表的只读查询服务（H20-EXPORT-APPROVAL-HTTP-QUERY-SERVICE / R1，R3 §3、§4、§6.3、§7.5）。
 *
 * <p>展示事实只从任务行与冻结列投影，窄范围授权另外读取归属元数据。不查 question、不调
 * planner/字段策略/估计器/导出策略、不读源数据、
 * 不重算指纹、不写审计、不触裁决/领取/下载。所有事实来源见 R3 §3.1 F-1..F-11。
 *
 * <p>两种分支的授权完全分开：owner 分支要 {@code query:read} 并保留既有
 * {@code contexts.game(job.gameId)} 语义；非 owner 分支要 {@code export:approve}，只按 game
 * 存在且启用、审批轴可读和持久化角色范围决定视图。窄范围还须核对冻结目标及其归属。
 */
@Service
public class ExportApprovalQueryService {

  private static final int DEFAULT_LIMIT = 30;
  private static final int MAX_LIMIT = 100;
  private static final String OWNER_PERMISSION = "query:read";
  private static final String APPROVER_PERMISSION = "export:approve";

  private final DatasetJobRepository jobs;
  private final DatasetJobApprovalSql approvalSql;
  private final AuthorizationService authorization;
  private final GameRepository games;
  private final RoutingJson routingJson;
  private final RoutingContextService contexts;
  private final ApprovalDisclosureTarget disclosureTarget;

  public ExportApprovalQueryService(
      DatasetJobRepository jobs,
      DatasetJobApprovalSql approvalSql,
      AuthorizationService authorization,
      GameRepository games,
      RoutingJson routingJson,
      RoutingContextService contexts,
      ApprovalDisclosureTarget disclosureTarget) {
    this.jobs = jobs;
    this.approvalSql = approvalSql;
    this.authorization = authorization;
    this.games = games;
    this.routingJson = routingJson;
    this.contexts = contexts;
    this.disclosureTarget = disclosureTarget;
  }

  /**
   * 单任务详情（R3 §4.3）。租户内取不到行时统一 {@code NOT_FOUND}：不存在与其他租户的行在
   * 本方法内不可区分，且消息不含 id、owner、指纹或其他租户事实。
   */
  @Transactional(readOnly = true)
  public JobDetailView detail(long jobId) {
    long tenant = TenantContext.require();
    Authentication authentication = authentication();
    DatasetJob job =
        jobs.findByTenantIdAndId(tenant, jobId)
            .orElseThrow(() -> new ApprovalQueryException(Reason.NOT_FOUND, "审批任务不存在"));
    if (authentication.getName().equals(job.getOwner())) {
      authorization.require(authentication, OWNER_PERMISSION);
      contexts.game(job.getGameId()); // owner 保留既有 game 上下文校验（缺/禁用 → IllegalArgumentException）
      return JobDetailView.of(job, hasApproval(job)
          ? approval(job, frozenSpec(job), ValueScope.TENANT, null) : null);
    }
    authorization.require(authentication, APPROVER_PERMISSION);
    requireEnabledGame(tenant, job.getGameId());
    if (!hasApproval(job)) {
      throw new ApprovalQueryException(Reason.NOT_APPLICABLE, "任务不在审批流程内");
    }
    var spec = frozenSpec(job);
    ScopedPermissionOutcome scope = authorization.resolveApprovalValuePermission(
        tenant, authentication, ApprovalDisclosureTarget.ids(job, spec));
    if (scope.covering() && scope.scope() != ApprovalValueScope.TENANT
        && !disclosureTarget.proven(job, spec)) {
      scope = ScopedPermissionOutcome.denied(ApprovalValueScopeReason.NO_COVERING_SCOPE);
    }
    ValueScope valueScope = scope.covering() ? ValueScope.valueOf(scope.scope().name()) : ValueScope.NONE;
    return JobDetailView.of(job, approval(job, spec, valueScope, scope.reason()));
  }

  /**
   * 待决列表一页（R3 §4.5）。只取 {@code limit+1} 行以判定 hasMore；不含 total、不做内存后过滤、
   * 不按值范围过滤。非法参数抛 {@link IllegalArgumentException}（未来 400 VALIDATION_ERROR，
   * 属于非法选择而非授权拒绝）。
   */
  @Transactional(readOnly = true)
  public PendingApprovalPage pending(Long afterId, Integer limit, Long gameId) {
    long tenant = TenantContext.require();
    Authentication authentication = authentication();
    authorization.require(authentication, APPROVER_PERMISSION);
    long cursor = cursor(afterId);
    int size = pageSize(limit);
    Long selection = selection(tenant, gameId);
    List<DatasetJobApprovalSql.PendingRow> rows =
        approvalSql.pendingPage(tenant, authentication.getName(), cursor, size, selection);
    boolean hasMore = rows.size() > size;
    List<DatasetJobApprovalSql.PendingRow> page = hasMore ? rows.subList(0, size) : rows;
    List<PendingApprovalView> items = page.stream().map(this::pendingView).toList();
    Long nextAfterId = hasMore && !page.isEmpty() ? page.get(page.size() - 1).id() : null;
    return new PendingApprovalPage(items, hasMore, nextAfterId);
  }

  /** 审批投影；NULL 轴与 NOT_REQUIRED 不进入审批链，详情整体为 null（历史行仍可看原详情）。 */
  private ApprovalDetailView approval(
      DatasetJob job,
      ExecutionContract.Spec spec,
      ValueScope valueScope,
      ApprovalValueScopeReason valueScopeReason) {
    ApprovalState state = job.getApprovalState();
    boolean valuesVisible = valueScope != ValueScope.NONE;
    FactsCompleteness facts =
        FactsCompleteness.ofColumns(
            job.getApprovalFingerprint(),
            job.getApprovalRulesVersion(),
            job.getFormat(),
            job.getAllowedMaxRows(),
            job.getAllowedMaxBytes());
    ApprovalSummaryReading summary = ApprovalSummaryReading.read(job.getApprovalSummaryJson());
    boolean pendingExpired = pendingExpired(job.getPendingExpiresAt());
    boolean decidable =
        "QUEUED".equals(job.getStatus()) && state == ApprovalState.PENDING && !pendingExpired;
    FormatProjection format = formatProjection(job.getFormat(), summary);
    return new ApprovalDetailView(
        state,
        job.getTenantId(),
        job.getPolicyStamp(),
        job.getRequestKey(),
        job.getApprovalFingerprint(),
        job.getApprovalRulesVersion(),
        job.getFormat(),
        format.executable(),
        format.source(),
        job.getAllowedMaxRows(),
        job.getAllowedMaxBytes(),
        job.getPendingExpiresAt(),
        pendingExpired,
        decidable,
        facts.complete(),
        facts.warnings(),
        valuesVisible,
        valueScope,
        valuesVisible ? null : valueScopeReason,
        job.getApprovedBy(),
        job.getApprovedAt(),
        job.getApprovalValidUntil(),
        summary.status(),
        summary.summary(),
        frozenQuery(spec, valuesVisible));
  }

  private static boolean hasApproval(DatasetJob job) {
    return job.getApprovalState() != null && job.getApprovalState() != ApprovalState.NOT_REQUIRED;
  }

  /**
   * specJson 只经 {@link RoutingJson} 反序列化为 {@link ExecutionContract.Spec}；任何不可读或
   * 结构不完整都收敛为受控 {@code FACTS_CORRUPT}，不回显原文、过滤值或异常信息。
   */
  private ExecutionContract.Spec frozenSpec(DatasetJob job) {
    ExecutionContract.Spec spec;
    try {
      spec = routingJson.read(job.getSpecJson(), ExecutionContract.Spec.class);
    } catch (RuntimeException unreadable) {
      throw corrupt();
    }
    return spec;
  }

  private FrozenQueryView frozenQuery(ExecutionContract.Spec spec, boolean valuesVisible) {
    if (spec == null
        || spec.definition() == null
        || spec.stamp() == null
        || spec.definition().fields() == null
        || spec.definition().filters() == null
        || spec.definition().sort() == null) {
      throw corrupt();
    }
    // 反序列化成功不等于形状可投影：filters/sort 可含 null 元素，versions 可含 null 值，
    // fields/aggregation 也可含 null。投影是纯内存映射，任何这类转换失败都只说明冻结结构
    // 无法按只读视图表达；在此收敛为受控 FACTS_CORRUPT，避免普通 NPE/IAE 逃逸。仓储与授权
    // 异常发生在本方法之外，不经过此 catch。
    try {
      return FrozenQueryView.of(spec, valuesVisible);
    } catch (RuntimeException unprojectable) {
      throw corrupt();
    }
  }

  /**
   * formatExecutable 来源：摘要快照优先，其次当前能力注解。能力注解只对可识别格式给出；
   * 列缺失与未知历史值都返回 null + UNKNOWN，且不影响原始 format 与完整性投影。
   */
  private static FormatProjection formatProjection(
      String format, ApprovalSummaryReading summary) {
    if (summary.status() == SummaryStatus.AVAILABLE) {
      return new FormatProjection(
          summary.summary().formatExecutable(), FormatExecutableSource.SUMMARY);
    }
    ExportFormat capability = ExportFormat.parseOrNull(format);
    if (capability == null) return new FormatProjection(null, FormatExecutableSource.UNKNOWN);
    return new FormatProjection(capability.executable(), FormatExecutableSource.CAPABILITY);
  }

  /** DB 时钟判定待决过期（R3 §2.4.2）；NULL 期限永不超时。 */
  private boolean pendingExpired(Instant pendingExpiresAt) {
    if (pendingExpiresAt == null) return false;
    Instant now = approvalSql.dbNow();
    return now != null && !pendingExpiresAt.isAfter(now);
  }

  private PendingApprovalView pendingView(DatasetJobApprovalSql.PendingRow row) {
    FactsCompleteness facts =
        FactsCompleteness.ofColumns(
            row.fingerprint(),
            row.rulesVersion(),
            row.format(),
            row.allowedMaxRows(),
            row.allowedMaxBytes());
    ApprovalSummaryReading summary = ApprovalSummaryReading.read(row.summaryJson());
    return new PendingApprovalView(
        row.id(),
        row.owner(),
        row.gameId(),
        row.questionId(),
        row.questionName(),
        row.scheduleId(),
        row.createdAt(),
        row.pendingExpiresAt(),
        row.pendingExpired(),
        row.format(),
        row.allowedMaxRows(),
        row.allowedMaxBytes(),
        row.fingerprint(),
        row.rulesVersion(),
        facts.complete(),
        facts.warnings(),
        summary.status(),
        summary.summary());
  }

  /** 审批分支的 game 存在/启用校验（R3 §4.3）：缺失或禁用 → {@code SCOPE_DISABLED}。 */
  private void requireEnabledGame(long tenant, Long gameId) {
    if (gameId == null
        || games.findByTenantIdAndId(tenant, gameId).filter(Game::isEnabled).isEmpty()) {
      throw new ApprovalQueryException(Reason.SCOPE_DISABLED, "任务所属游戏在当前租户不可用");
    }
  }

  /** effectiveGameId（R3 §4.5）：显式参数优先，否则当前已选 game；只作选择过滤，不是授权。 */
  private Long selection(long tenant, Long gameId) {
    Long selected = gameId != null ? gameId : TenantContext.gameId();
    if (selected == null) return null;
    games
        .findByTenantIdAndId(tenant, selected)
        .filter(Game::isEnabled)
        .orElseThrow(() -> new IllegalArgumentException("游戏不存在或已禁用"));
    return selected;
  }

  private static long cursor(Long afterId) {
    if (afterId == null) return 0L;
    if (afterId < 0) throw new IllegalArgumentException("afterId 不能为负数");
    return afterId;
  }

  private static int pageSize(Integer limit) {
    if (limit == null) return DEFAULT_LIMIT;
    if (limit < 1 || limit > MAX_LIMIT) throw new IllegalArgumentException("limit 必须在 1..100 之间");
    return limit;
  }

  private static ApprovalQueryException corrupt() {
    return new ApprovalQueryException(Reason.FACTS_CORRUPT, "任务冻结事实无法读取");
  }

  private static Authentication authentication() {
    Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
    if (authentication == null || !authentication.isAuthenticated()) {
      throw new AccessDeniedException("请重新登录");
    }
    return authentication;
  }

  private record FormatProjection(Boolean executable, FormatExecutableSource source) {}
}
