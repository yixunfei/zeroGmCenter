package com.gmweb.queryexecution;

import com.gmweb.datasource.RelativeTime;
import com.gmweb.queryexecution.ExecutionContract.ExportRequest;
import com.gmweb.queryexecution.ExecutionContract.JobView;
import com.gmweb.queryexecution.ExecutionContract.Spec;
import com.gmweb.queryexecution.approval.ApprovalDecision;
import com.gmweb.queryexecution.approval.ApprovalFacts;
import com.gmweb.queryexecution.approval.ApprovalReason;
import com.gmweb.queryexecution.approval.ApprovalState;
import com.gmweb.queryexecution.approval.ApprovalSummary;
import com.gmweb.queryexecution.approval.ApprovalSummaryCodec;
import com.gmweb.queryexecution.approval.ApprovalSummaryProjector;
import com.gmweb.queryexecution.approval.ApprovalFactSnapshot;
import com.gmweb.queryexecution.approval.ApprovalFingerprintCalculator;
import com.gmweb.queryexecution.approval.ExportApprovalAdmissionFactSource;
import com.gmweb.queryexecution.approval.ExportApprovalAdmissionFactSource.CallerFacts;
import com.gmweb.queryexecution.approval.ExportApprovalAdmissionRules;
import com.gmweb.queryexecution.approval.ExportApprovalDecider;
import com.gmweb.queryexecution.approval.ExportApprovalFactsAdapter;
import com.gmweb.queryexecution.approval.ExportFormat;
import com.gmweb.queryexecution.approval.ExportSizeEstimator;
import com.gmweb.queryexecution.approval.ScopeCategory;
import com.gmweb.queryexecution.approval.SizeEstimate;
import com.gmweb.questions.QuestionContract.View;
import com.gmweb.routing.DatasetQueryPlanner.Prepared;
import com.gmweb.routing.RoutingJson;
import com.gmweb.security.TenantContext;
import com.gmweb.service.AuditService;
import java.nio.charset.StandardCharsets;
import java.sql.SQLException;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import javax.sql.DataSource;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

/**
 * 新数据集导出审批受理服务（H20-EXPORT-APPROVAL-ADMISSION-WIRING / R1；R5 §3.3/§7.4/§9.1/§10.1）。
 *
 * <p>三入口（手动 submit、计划 trigger/dispatch、恢复所需的重新受理）复用本服务的同一
 * 受理顺序与同一事实/指纹来源，严格按以下次序执行：
 * <ol>
 *   <li>主体/范围授权：{@link ExportPolicy#admit}（query:read + export:request、版本、
 *       执行戳一致性、HTTP 完整分页、字段 EXPORT 许可——REJECT 条件在建行前抛出）；</li>
 *   <li>事实装配与四步归一化：{@link ExportApprovalAdmissionFactSource#assemble} →
 *       {@link ExportApprovalFactsAdapter#adapt}（同一输入，同一归一化，POLICY 与
 *       FINGERPRINT 双模型一致）；</li>
 *   <li>{@link ExportApprovalDecider} 三值判断；REJECT 在任何 INSERT、文件或
 *       DATASET_EXPORT_QUEUED 审计之前以类型化错误返回，任务行数不变；</li>
 *   <li>规范指纹（{@link ApprovalFingerprintCalculator}）与规则版本；</li>
 *   <li>冻结 allowed_max_rows/allowed_max_bytes/format/approval_fingerprint/
 *       approval_rules_version/approval_state 等事实；</li>
 *   <li>新 job 建行与 DATASET_EXPORT_QUEUED 审计；REQUIRED 同事务追加
 *       EXPORT_APPROVAL_REQUIRED 审计，PENDING 行按 P-2 写待决期限（未配置写 NULL，
 *       不伪造批准有效期）。</li>
 * </ol>
 *
 * <p>幂等与冲突（R5 §3.3/§7.2/§7.4）：受理在调用方事务内先取租户行锁并查锚
 * （tenant+owner+requestKey）。同键同指纹 → 复用原行（无新审计、无新行）；同键异指纹
 * （含计划身份/手动身份同键、相同键不同指纹）→ 受控 409 冲突，不覆盖原行；锚行无
 * 受理指纹（受理前历史行或旧链行）→ 同样受控冲突，不把旧行当作新审批事实。REPEATABLE
 * READ 旧视图可能先于租户锁形成而漏读已提交锚（R5 §7.2），租户行锁不排除全部并发冲突；
 * 残余冲突由数据库唯一键 uq_dataset_job_request 在 INSERT 处真实裁决，负方异常传播出
 * 最外层事务后由 submitOnce/triggerOnce 门面在新事务重查（本服务不吞异常、不把完整性
 * 异常归类为幂等成功）。
 *
 * <p>领域拒绝与写入/审计异常的边界（H20-ADMISSION-WIRING-DISPATCH-ATOMICITY-01）：
 * 建行/审计写入之前的领域阶段内，IllegalArgumentException/IllegalStateException 语义的
 * 拒绝/冲突统一包装为 {@link ExportAdmissionRejectException}（400 语义）/
 * {@link ExportAdmissionConflictException}（409 语义），消息与原因保留；写入阶段
 * （建行、P-2 期限、审计）的任何异常不属于领域拒绝，不包装、原样传播，令调用方最外层
 * 事务（手动 submit、trigger 计划锁、dispatch 计划锁）整体回滚。
 *
 * <p>边界：本卡只做受理装配。worker claim、A4/A5/A6、JSON writer、DailyExportQuota、
 * 真实下载接审批行均不在本卡；不重写 DECISION-CORE 裁决内核；不接 approve/reject HTTP 端点。
 */
@Service
public class ExportAdmissionService {

  static final String ACTION_QUEUED = "DATASET_EXPORT_QUEUED";
  static final String ACTION_APPROVAL_REQUIRED = "EXPORT_APPROVAL_REQUIRED";
  static final String REQUEST_KEY_UNIQUE_CONSTRAINT = "uq_dataset_job_request";

  private final ExportPolicy policy;
  private final DatasetJobRepository jobs;
  private final RoutingJson json;
  private final AuditService audit;
  private final ExecutionLimits limits;
  private final ExportApprovalAdmissionRules rules;
  private final JdbcTemplate jdbc;
  private final boolean mysqlDialect;

  private final ExportApprovalDecider decider = new ExportApprovalDecider();
  private final ApprovalFingerprintCalculator fingerprints = new ApprovalFingerprintCalculator();

  public ExportAdmissionService(
      ExportPolicy policy,
      DatasetJobRepository jobs,
      RoutingJson json,
      AuditService audit,
      ExecutionLimits limits,
      ExportApprovalAdmissionRules rules,
      JdbcTemplate jdbc,
      DataSource dataSource) {
    this.policy = policy;
    this.jobs = jobs;
    this.json = json;
    this.audit = audit;
    this.limits = limits;
    this.rules = rules;
    this.jdbc = jdbc;
    this.mysqlDialect = probeMysql(dataSource);
  }

  /**
   * 唯一受理入口：在调用方事务内执行完整受理（手动 submit 的事务、计划 trigger 的
   * 计划锁事务、dispatch 的计划锁事务或恢复重试的新事务）。建行前的领域拒绝/冲突以
   * {@link ExportAdmissionRejectException}（HTTP 400 语义）/
   * {@link ExportAdmissionConflictException}（HTTP 409 语义）抛出；权限缺失由
   * {@link ExportPolicy} 抛 {@link org.springframework.security.access.AccessDeniedException}
   * （HTTP 403）。写入/审计阶段的异常不属于领域拒绝，原样传播并使调用方最外层事务
   * 整体回滚（H20-ADMISSION-WIRING-DISPATCH-ATOMICITY-01）。
   */
  public JobView admit(long questionId, ExportRequest request, Long scheduleId) {
    Objects.requireNonNull(request, "request 缺失：导出请求为受理必需输入");
    AdmissionDraft draft;
    try {
      draft = classify(questionId, request, scheduleId);
    } catch (IllegalArgumentException failure) {
      throw new ExportAdmissionRejectException(failure.getMessage(), failure);
    } catch (IllegalStateException failure) {
      throw new ExportAdmissionConflictException(failure.getMessage(), failure);
    }
    if (draft.reuse() != null) return draft.reuse();
    return createRow(draft);
  }

  /**
   * 建行前领域分类阶段（H20-ADMISSION-WIRING-DISPATCH-ATOMICITY-01）：在发生任何
   * 建行/审计写入之前，完成授权、租户锁与锚查、事实装配与归一、三值判定、规范指纹、
   * 同键复用/冲突分类与队列额度校验。本阶段内 IllegalArgumentException/IllegalStateException
   * 语义的拒绝/冲突即领域拒绝（版本/权限后的装配门、409 冲突、额度上限），由
   * {@link #admit} 包装为明确领域类型；数据库读取等基础结构异常不受此包装影响。
   */
  private AdmissionDraft classify(long questionId, ExportRequest request, Long scheduleId) {
    // ---- 1. 主体/范围授权（含版本、执行戳、HTTP 完整分页、字段 EXPORT 许可） ----
    if (request.version() == null) throw new IllegalArgumentException("导出需指定保存的查询版本");
    ExportPolicy.Admission admission = policy.admit(questionId, request.version(), request.parameters());
    View question = admission.question();
    long tenant = TenantContext.require();
    String owner = DatasetJobService.actor();

    // ---- 2. 幂等锚：租户行锁边界内先查后插（保留既有锁序） ----
    jdbc.queryForObject("select id from tenants where id=? for update", Long.class, tenant);
    var prior = jobs.findByTenantIdAndOwnerAndRequestKey(tenant, owner, request.requestKey());

    Spec spec = frozenSpec(admission, prior.orElse(null), request.version());
    String specJson = json.write(spec);
    if (specJson.getBytes(StandardCharsets.UTF_8).length > 60_000)
      throw new IllegalArgumentException("冻结查询配置过长，请缩短运行参数");
    // ---- 3. 事实装配与四步归一化 → 三值判定 → 指纹（同一事实来源） ----
    ApprovalFacts facts;
    ApprovalFactSnapshot snapshot;
    ApprovalDecision decision;
    String fingerprint;
    {
      ExportApprovalFactsAdapter.Outcome adapted = assemble(admission, spec, request, scheduleId, tenant, owner);
      if (adapted instanceof ExportApprovalFactsAdapter.Outcome.Rejected rejected)
        throw new IllegalArgumentException(
            "导出申请被拒绝: " + rejected.reason());
      var adaptedOk = (ExportApprovalFactsAdapter.Outcome.Adapted) adapted;
      facts = adaptedOk.facts();
      snapshot = adaptedOk.snapshot();
      decision = decider.decide(facts);
      if (decision.kind() == ApprovalDecision.Kind.REJECT)
        throw new IllegalArgumentException("导出申请被拒绝: " + decision.reasons());
      fingerprint = fingerprints.fingerprint(snapshot);
    }

    // ---- 4. 同键复用/冲突分类（建行前；不覆盖原行，不把无指纹旧行当新审批事实） ----
    if (prior.isPresent()) {
      DatasetJob anchor = prior.get();
      if (anchor.getQuestionId() != questionId || anchor.getQuestionVersion() != request.version())
        throw new IllegalArgumentException("请求标识已用于其他查询");
      String anchorFingerprint = anchor.getApprovalFingerprint();
      if (anchorFingerprint == null)
        throw new IllegalStateException("请求标识已被受理前的历史任务占用，请更换请求标识");
      if (!anchorFingerprint.equals(fingerprint))
        throw new IllegalStateException("请求标识已用于不同导出事实，不能复用");
      return new AdmissionDraft(questionId, request, scheduleId, tenant, owner,
          admission, specJson, facts, decision, fingerprint, JobView.of(anchor));
    }

    if (jobs.countByTenantIdAndStatusIn(tenant, List.of("QUEUED", "RUNNING")) >= 100)
      throw new IllegalStateException("企业待执行任务达到上限，请稍后重试");
    return new AdmissionDraft(questionId, request, scheduleId, tenant, owner,
        admission, specJson, facts, decision, fingerprint, null);
  }

  private Spec frozenSpec(ExportPolicy.Admission admission, DatasetJob anchor, long version) {
    var question = admission.question();
    var definition = admission.definition();
    if (!definition.hasRelativeTime()) return new Spec(question.datasetId(), definition, question.stamp());
    boolean replay = anchor != null && anchor.getQuestionId() == question.id() && anchor.getQuestionVersion() == version
        && anchor.getApprovalFingerprint() != null;
    var windows = replay ? json.read(anchor.getSpecJson(), Spec.class).relativeTimeBounds()
        : RelativeTime.resolveAll(definition.allFilters(), Instant.now());
    return new Spec(question.datasetId(), definition, question.stamp(), windows);
  }

  /**
   * 写入阶段：完整冻结事实与 QUEUED 状态同一事务建行；本阶段任何异常（审计失败、
   * 数据库完整性异常等）原样传播，不被包装为领域拒绝，使调用方最外层事务整体回滚。
   */
  private JobView createRow(AdmissionDraft draft) {
    ExportRequest request = draft.request();
    View question = draft.admission().question();
    boolean required = draft.decision().kind() == ApprovalDecision.Kind.REQUIRED;
    // 摘要展示投影（R3 §3.3）：在写入任务行之前由同一次受理事实折叠并编码一次。
    // 编码是纯函数、不写库；失败即写入阶段异常，最外层受理事务整体回滚，不产生半行。
    String approvalSummaryJson = encodeSummary(draft);
    DatasetJob job = new DatasetJob();
    job.setTenantId(draft.tenant());
    job.setGameId(question.gameId());
    job.setOwner(draft.owner());
    job.setQuestionId(draft.questionId());
    job.setQuestionVersion(request.version());
    job.setRetainedQuestionRevision(true);
    job.setName(question.name());
    job.setScheduleId(draft.scheduleId());
    job.setRequestKey(request.requestKey());
    job.setPolicyStamp(draft.admission().policyStamp());
    job.setSpecJson(draft.specJson());
    job.setApprovalState(required ? ApprovalState.PENDING : ApprovalState.NOT_REQUIRED);
    job.setApprovalFingerprint(draft.fingerprint());
    job.setApprovalRulesVersion(rules.config().rulesVersion());
    job.setAllowedMaxRows(draft.decision().budget().rows());
    job.setAllowedMaxBytes(draft.decision().budget().bytes());
    job.setFormat(request.format().name());
    job.setApprovalSummaryJson(approvalSummaryJson);
    job = jobs.saveAndFlush(job);

    // P-2 待决期限：数据库时钟 now+ttl；未配置写 NULL（不自动超时，不伪造批准有效期）。
    Long pendingTtl = rules.pendingTtlSeconds();
    if (required && pendingTtl != null) setPendingDeadline(job.getId(), pendingTtl);

    // ---- 审计：QUEUED 与（REQUIRED 时）EXPORT_APPROVAL_REQUIRED 同事务 ----
    audit.record(draft.owner(), ACTION_QUEUED, job.getId().toString(),
        "questionId=" + draft.questionId());
    if (required) {
      audit.record(
          draft.owner(),
          ACTION_APPROVAL_REQUIRED,
          job.getId().toString(),
          "jobId=" + job.getId()
              + ";fp=" + draft.fingerprint().substring(0, 12)
              + ";rules=" + rules.config().rulesVersion()
              + ";reasons=" + draft.decision().reasons()
              + ";estimate=" + rowsEstimateCategory(draft.facts()));
    }
    return JobView.of(job);
  }

  /** 建行前领域分类结果：reuse 非空表示同键同指纹复用原行（无新行、无新审计）。 */
  private record AdmissionDraft(
      long questionId,
      ExportRequest request,
      Long scheduleId,
      long tenant,
      String owner,
      ExportPolicy.Admission admission,
      String specJson,
      ApprovalFacts facts,
      ApprovalDecision decision,
      String fingerprint,
      JobView reuse) {}

  /**
   * 只分类 uq_dataset_job_request 唯一键冲突（R5 §7.4）：并发受理撞请求键唯一约束时，
   * 负方事务整体回滚后由无事务门面在新事务重查。其他完整性异常（外键、CHECK 等）
   * 返回 false 并原样传播，绝不吞掉或误归为幂等成功。约束名比较不区分大小写：
   * 真实 MySQL 违规消息含小写 uq_dataset_job_request，真实 H2 将未加引号的约束名
   * 存储为大写 UQ_DATASET_JOB_REQUEST（H20-ADMISSION-WIRING-TX-EVIDENCE-01 双库实测）。
   */
  public static boolean isRequestKeyConflict(DataIntegrityViolationException failure) {
    Throwable current = failure;
    while (current != null) {
      String message = current.getMessage();
      if (message != null
          && message.toLowerCase().contains(REQUEST_KEY_UNIQUE_CONSTRAINT)) return true;
      current = current.getCause();
    }
    return false;
  }

  // ---- 事实装配：来源显式、无第二指纹/规则来源 ----

  /**
   * 摘要展示投影的唯一写入点（R3 §3.3）：同一次受理事实 + 同一次判定 + 受理时执行上限快照
   * 折叠为严格 {@code approval-summary-v1} JSON。复用路径不经此处，因此同键同指纹复用原行
   * 不会重写既有摘要；REJECT 在 {@link #classify} 已抛出，不会到达本方法。
   *
   * <p>编码拒绝属服务端事实/配置不一致，不是调用方输入错误，故转为
   * {@link IllegalStateException}（HTTP 409 INVALID_STATE，与审计写入失败同一受控语义），
   * 使调用方最外层事务整体回滚而不被误归为 400 校验失败或幂等成功。
   */
  private String encodeSummary(AdmissionDraft draft) {
    try {
      ApprovalSummary summary =
          ApprovalSummaryProjector.project(draft.facts(), draft.decision(), limits);
      return ApprovalSummaryCodec.encode(summary);
    } catch (IllegalArgumentException failure) {
      throw new IllegalStateException("审批摘要投影编码失败: " + failure.getMessage(), failure);
    }
  }

  private ExportApprovalFactsAdapter.Outcome assemble(
      ExportPolicy.Admission admission, Spec spec, ExportRequest request, Long scheduleId, long tenant, String owner) {
    View question = admission.question();
    Prepared plan = admission.plan();
    CallerFacts callerFacts =
        new CallerFacts(
            tenant,
            owner,
            scheduleId,
            request.version(),
            new CallerFacts.QuestionFacts(
                question.id(), question.version(), question.datasetId()),
            request.requestKey(),
            spec,
            plan.dataset().fields(),
            Boolean.TRUE,
            admission.fieldProfile(),
            admission.policyStamp(),
            scheduleId == null ? ScopeCategory.SELF_SINGLE_GAME : ScopeCategory.SCHEDULED_ON_BEHALF,
            sourceHttp(plan),
            completeHttpPagination(plan),
            request.format(),
            request.requestedMaxRows(),
            request.requestedMaxBytes(),
            limits,
            rules.config(),
            ExportSizeEstimator.noBounds());
    var outcome = ExportApprovalAdmissionFactSource.assemble(callerFacts);
    if (outcome instanceof ExportApprovalAdmissionFactSource.Outcome.Rejected rejected)
      throw new IllegalArgumentException("导出受理事实缺失: " + rejected.reason().controlledMessage());
    var assembled =
        (ExportApprovalAdmissionFactSource.Outcome.Assembled) outcome;
    return ExportApprovalFactsAdapter.adapt(assembled.request());
  }

  private static boolean sourceHttp(Prepared plan) {
    return "HTTP_JSON".equals(plan.summary().sourceType());
  }

  private static boolean completeHttpPagination(Prepared plan) {
    if (!sourceHttp(plan)) return false;
    return plan.physical() != null
        && (plan.physical().httpPagination() != null
            || plan.physical().httpOffsetPagination() != null
            || plan.physical().httpCursorPagination() != null);
  }

  private static String rowsEstimateCategory(ApprovalFacts facts) {
    return facts.rowsEstimate() instanceof SizeEstimate.Known ? "KNOWN" : "UNKNOWN";
  }

  // ---- P-2 待决期限：数据库时钟为权威（与 DECISION-CORE 同一方言选择） ----

  private void setPendingDeadline(long jobId, long ttlSeconds) {
    jdbc.update(
        mysqlDialect
            ? "UPDATE dataset_execution_jobs SET pending_expires_at=DATE_ADD(UTC_TIMESTAMP(6),"
                + " INTERVAL ? SECOND) WHERE id=?"
            : "UPDATE dataset_execution_jobs SET pending_expires_at=DATEADD('SECOND', ?,"
                + " CURRENT_TIMESTAMP(6)) WHERE id=?",
        ttlSeconds,
        jobId);
  }

  private static boolean probeMysql(DataSource dataSource) {
    String product;
    try (var connection = dataSource.getConnection()) {
      product = connection.getMetaData().getDatabaseProductName();
    } catch (SQLException e) {
      throw new IllegalStateException("无法识别数据库以选择受理SQL方言", e);
    }
    if ("MySQL".equalsIgnoreCase(product)) return true;
    if ("H2".equalsIgnoreCase(product)) return false;
    throw new IllegalStateException("导出受理不支持数据库: " + product);
  }
}
