package com.gmweb.queryexecution;

import com.gmweb.queryexecution.ExportApprovalDecisionCommand.Verdict;
import com.gmweb.queryexecution.approval.ApprovalState;
import com.gmweb.queryexecution.approval.ApprovedTtlPolicy;
import com.gmweb.queryexecution.approval.query.FactsCompleteness;
import com.gmweb.security.AuthorizationService;
import com.gmweb.security.TenantContext;
import com.gmweb.service.AuditService;
import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;
import jakarta.persistence.PersistenceContext;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.regex.Pattern;
import javax.sql.DataSource;
import org.hibernate.engine.spi.EntityEntry;
import org.hibernate.engine.spi.EntityKey;
import org.hibernate.engine.spi.SessionImplementor;
import org.hibernate.engine.spi.Status;
import org.hibernate.persister.entity.EntityPersister;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 独立审批裁决事务内核（R5 §5.3/§5.5/§10.3）。HTTP 路由只做严格请求解析与 P-3 门禁并
 * 委托本类；事务、授权、CAS、分类与审计边界仍全部在本类。
 *
 * <p>双 CAS（G-1/G-1R）以数据库 UTC 时钟为裁决权威：截止判定、approved_at 与
 * approval_valid_until 全部在 SQL 内由 DB 时钟计算，不以 Java 时钟替代。CAS 更新 1 行
 * 才写对应裁决审计（EXPORT_APPROVAL_APPROVED/REJECTED），与更新同连接同事务，审计失败
 * 整体回滚。0 行时同事务同连接 SELECT ... FOR UPDATE 当前读并按 §5.5 唯一顺序分类，
 * 锁保持至分类完成。租户与审批人身份一律取自已验证安全上下文；指纹在触行前校验并规范
 * 为小写后比较；P-3 批准 TTL 未显式配置正值时裁决入口失败关闭。
 */
@Service
public class ExportApprovalDecisionService {

  static final String APPROVAL_PERMISSION = "export:approve";
  static final String ACTION_APPROVED = "EXPORT_APPROVAL_APPROVED";
  static final String ACTION_REJECTED = "EXPORT_APPROVAL_REJECTED";
  static final String REJECT_FAILURE = "审批已拒绝";
  private static final Pattern FINGERPRINT_PATTERN = Pattern.compile("^[0-9a-fA-F]{64}$");
  private static final String CASE_COLUMNS =
      "status, owner, approval_state, approval_fingerprint, approved_by, approved_at,"
          + " approval_valid_until";

  private final JdbcTemplate jdbc;
  private final AuditService audit;
  private final AuthorizationService authorization;
  private final String approvedTtlProperty;
  private final boolean mysqlDialect;

  @PersistenceContext private EntityManager entityManager;

  public ExportApprovalDecisionService(
      JdbcTemplate jdbc,
      AuditService audit,
      AuthorizationService authorization,
      DataSource dataSource,
      @Value("${app.platform.query.approval-approved-ttl-seconds:}")
          String approvedTtlProperty) {
    this.jdbc = jdbc;
    this.audit = audit;
    this.authorization = authorization;
    this.approvedTtlProperty = approvedTtlProperty;
    this.mysqlDialect = probeMysql(dataSource);
  }

  /** 唯一裁决入口；权限/指纹/自审不被幂等跳过，迟到首次裁决与同向重试是不同操作。 */
  @Transactional
  public ExportApprovalDecisionResult decide(ExportApprovalDecisionCommand command) {
    long ttlSeconds = requireApprovedTtlSeconds();
    long tenant = TenantContext.require();
    String actor = DatasetJobService.actor();
    authorization.require(
        SecurityContextHolder.getContext().getAuthentication(), APPROVAL_PERMISSION);
    String fingerprint = normalizeFingerprint(command.approvalFingerprint());
    int updated = executeCas(tenant, actor, command.jobId(), command.verdict(), fingerprint, ttlSeconds);
    if (updated == 1) return decided(tenant, command.jobId(), actor, command.verdict());
    return classify(tenant, command.jobId(), actor, fingerprint, command.verdict());
  }

  /** P-3 显式正值门禁：未配置/非法/非正数一律禁用裁决入口，禁止产生 NULL 批准有效期。 */
  private long requireApprovedTtlSeconds() {
    ApprovedTtlPolicy.Result state = ApprovedTtlPolicy.parse(approvedTtlProperty);
    if (state instanceof ApprovedTtlPolicy.Configured configured) return configured.seconds();
    throw new ExportApprovalDecisionUnavailableException(
        ((ApprovedTtlPolicy.Unavailable) state).message());
  }

  private static String normalizeFingerprint(String fingerprint) {
    if (fingerprint == null || !FINGERPRINT_PATTERN.matcher(fingerprint).matches())
      throw new IllegalArgumentException("approvalFingerprint 必须为完整64位hex");
    return fingerprint.toLowerCase(Locale.ROOT);
  }

  private static boolean probeMysql(DataSource dataSource) {
    String product;
    try (var connection = dataSource.getConnection()) {
      product = connection.getMetaData().getDatabaseProductName();
    } catch (SQLException e) {
      throw new IllegalStateException("无法识别数据库以选择裁决SQL方言", e);
    }
    if ("MySQL".equalsIgnoreCase(product)) return true;
    if ("H2".equalsIgnoreCase(product)) return false;
    throw new IllegalStateException("审批裁决内核不支持数据库: " + product);
  }

  private String clock() {
    return mysqlDialect ? "UTC_TIMESTAMP(6)" : "CURRENT_TIMESTAMP(6)";
  }

  private String plusSeconds(String operand) {
    return mysqlDialect
        ? "DATE_ADD(" + operand + ", INTERVAL ? SECOND)"
        : "DATEADD('SECOND', ?, " + operand + ")";
  }

  private String approveCasSql() {
    return "UPDATE dataset_execution_jobs SET approval_state='APPROVED', approved_by=?,"
        + " approved_at=" + clock() + ", approval_valid_until=" + plusSeconds(clock())
        + ", pending_expires_at=NULL"
        + " WHERE id=? AND tenant_id=? AND status='QUEUED' AND approval_state='PENDING'"
        + " AND owner<>? AND approval_fingerprint=?"
        + " AND (pending_expires_at IS NULL OR pending_expires_at>" + clock() + ")";
  }

  private String rejectCasSql() {
    return "UPDATE dataset_execution_jobs SET approval_state='REJECTED', approved_by=?,"
        + " approved_at=" + clock() + ", status='FAILED', failure='" + REJECT_FAILURE + "',"
        + " finished_at=" + clock() + ", lease_token=NULL, lease_until=NULL,"
        + " pending_expires_at=NULL"
        + " WHERE id=? AND tenant_id=? AND status='QUEUED' AND approval_state='PENDING'"
        + " AND owner<>? AND approval_fingerprint=?"
        + " AND (pending_expires_at IS NULL OR pending_expires_at>" + clock() + ")";
  }

  private int executeCas(
      long tenant, String actor, long jobId, Verdict verdict, String fingerprint, long ttlSeconds) {
    // 穷举 switch：verdict 由命令构造边界保证非空且仅 APPROVE/REJECT，
    // 结构上杜绝"非 APPROVE 即拒绝"的隐式落入。
    return switch (verdict) {
      case APPROVE -> jdbc.update(approveCasSql(), actor, ttlSeconds, jobId, tenant, actor, fingerprint);
      case REJECT -> jdbc.update(rejectCasSql(), actor, jobId, tenant, actor, fingerprint);
    };
  }

  private record Row(
      String status,
      String owner,
      String approvalState,
      String fingerprint,
      String rulesVersion,
      String format,
      Long allowedMaxRows,
      Long allowedMaxBytes,
      String approvedBy,
      java.time.Instant approvedAt,
      java.time.Instant approvalValidUntil,
      String failure,
      java.time.Instant finishedAt,
      String leaseToken,
      java.time.Instant leaseUntil,
      java.time.Instant pendingExpiresAt,
      boolean pendingExpired) {}

  private Row mapRow(ResultSet rs, int ignored) throws SQLException {
    return new Row(
        rs.getString("status"),
        rs.getString("owner"),
        rs.getString("approval_state"),
        rs.getString("approval_fingerprint"),
        rs.getString("approval_rules_version"),
        rs.getString("format"),
        rs.getObject("allowed_max_rows", Long.class),
        rs.getObject("allowed_max_bytes", Long.class),
        rs.getString("approved_by"),
        instant(rs, "approved_at"),
        instant(rs, "approval_valid_until"),
        rs.getString("failure"),
        instant(rs, "finished_at"),
        rs.getString("lease_token"),
        instant(rs, "lease_until"),
        instant(rs, "pending_expires_at"),
        rs.getInt("pending_expired") == 1);
  }

  private static java.time.Instant instant(ResultSet rs, String column) throws SQLException {
    java.sql.Timestamp value = rs.getTimestamp(column);
    return value == null ? null : value.toInstant();
  }

  /** CAS 命中 1 行后的事实装配与同事务审计；审计失败整体回滚，不产生半提交裁决。 */
  private ExportApprovalDecisionResult decided(long tenant, long jobId, String actor, Verdict verdict) {
    Row row =
        jdbc.queryForObject(
            "SELECT " + CASE_COLUMNS + ", approval_rules_version, format, allowed_max_rows,"
                + " allowed_max_bytes, failure, finished_at, lease_token, lease_until,"
                + " pending_expires_at, 0 AS pending_expired"
                + " FROM dataset_execution_jobs WHERE id=? AND tenant_id=?",
            this::mapRow,
            jobId,
            tenant);
    synchronizeManagedEntity(jobId);
    String action = verdict == Verdict.APPROVE ? ACTION_APPROVED : ACTION_REJECTED;
    String detail =
        "jobId=" + jobId + ";fp=" + row.fingerprint().substring(0, 12)
            + (row.rulesVersion() == null ? "" : ";rules=" + row.rulesVersion());
    audit.record(actor, action, Long.toString(jobId), detail);
    return asSuccess(
        verdict == Verdict.APPROVE
            ? ExportApprovalDecisionResult.Outcome.APPROVED
            : ExportApprovalDecisionResult.Outcome.REJECTED,
        row);
  }

  /**
   * 持久化上下文协调（H20-DECISION-CORE-JPA-STALE-01 修复，D03）。
   *
   * <p>缺陷机理：MySQL REPEATABLE READ 下 {@code EntityManager.find} 是一致性读；调用方事务
   * 若已用普通 SELECT 建立 RR 快照，find 只能从旧快照装入实体（不是当前读，即使先前已有
   * 锁定查询也不改变后续 JPA 普通读的快照）。同步一旦使其变脏，提交 flush 的整行 UPDATE
   * 会把旧快照的非审批字段一并写回，覆盖并发胜者已提交的更新（V02 实测 winner-new-name
   * 回退 decision-core）。
   *
   * <p>方案（局部协调，不改共享实体更新语义、不 clear/refresh 裸用/不 REQUIRES_NEW）：
   * <ul>
   *   <li>无托管实体：仅做持久化上下文内按键查找（{@code PersistenceContext.getEntity}，
   *       不触库、绝不 find）。没有需要保护的调用方实体，也不产生任何会被 flush 整行写回
   *       的托管实例；裁决事实已在行内并由返回值表达。
   *   <li>已有托管实体：先按 Hibernate 脏检查快照（EntityEntry.loadedState）逐属性捕获
   *       调用方未提交修改，再以本事务已持有的行锁（CAS UPDATE / FOR UPDATE）执行
   *       {@code refresh(PESSIMISTIC_WRITE)} 同连接当前读，把实体整体重置为数据库当前完整
   *       字段（含裁决结果与并发胜者提交的非审批字段），最后仅重放调用方未提交修改。
   *       后续 flush 因此只写出“调用方修改 + 数据库当前值”，不会回写旧 RR 快照。
   *   <li>调用方未提交修改：refresh 前显式捕获、refresh 后原样重放，不静默丢弃；若调用方
   *       与并发胜者修改同一列，属真实写写冲突，由最后提交者胜出，本方法不做额外裁决。
   *   <li>loadedState 为 null（只读实例/未初始化代理）或非 MANAGED 状态：flush 不会对其
   *       产生整行 UPDATE，直接跳过。
   * </ul>
   *
   * <p>拒绝的替代方案：clear() 丢弃调用方全部待提交修改；裸 refresh() 丢弃该实例上调用方
   * 未提交修改；REQUIRES_NEW 不阻止外层事务稍后 flush 旧实体；全局 @DynamicUpdate 改变
   * 实体更新语义且缺少局部证明。
   */
  private void synchronizeManagedEntity(long jobId) {
    SessionImplementor session = entityManager.unwrap(SessionImplementor.class);
    EntityPersister persister =
        session.getFactory().getRuntimeMetamodels().getMappingMetamodel()
            .getEntityDescriptor(DatasetJob.class);
    Object existing = session.getPersistenceContext().getEntity(new EntityKey(jobId, persister));
    if (!(existing instanceof DatasetJob job)) return;
    EntityEntry entry = session.getPersistenceContext().getEntry(job);
    if (entry == null || entry.getStatus() != Status.MANAGED) return;
    Object[] loaded = entry.getLoadedState();
    if (loaded == null) return;
    EntityPersister jobPersister = entry.getPersister();
    Object[] current = jobPersister.getPropertyValues(job);
    Object[] callerPending = new Object[current.length];
    boolean[] callerChanged = new boolean[current.length];
    for (int i = 0; i < current.length; i++) {
      callerChanged[i] = !Objects.equals(current[i], loaded[i]);
      callerPending[i] = current[i];
    }
    // 行锁已由本事务的 CAS UPDATE / FOR UPDATE 持有；refresh 的锁定读是同连接当前读，
    // 只会读到最新已提交数据与本事务未提交裁决，不会引入新的锁等待。
    entityManager.refresh(job, LockModeType.PESSIMISTIC_WRITE);
    Object[] reconciled = jobPersister.getPropertyValues(job);
    for (int i = 0; i < reconciled.length; i++)
      if (callerChanged[i]) reconciled[i] = callerPending[i];
    jobPersister.setPropertyValues(job, reconciled);
  }

  /** §5.5 CAS 零行后的唯一有序分类；行锁保持至分类完成，禁止 RR 普通快照。 */
  private ExportApprovalDecisionResult classify(
      long tenant, long jobId, String actor, String fingerprint, Verdict verdict) {
    List<Row> rows =
        jdbc.query(
            "SELECT " + CASE_COLUMNS
                + ", approval_rules_version, format, allowed_max_rows, allowed_max_bytes, failure,"
                + " finished_at, lease_token, lease_until, pending_expires_at,"
                + " CASE WHEN pending_expires_at IS NOT NULL"
                + " AND pending_expires_at<=" + clock()
                + " THEN 1 ELSE 0 END AS pending_expired"
                + " FROM dataset_execution_jobs WHERE id=? AND tenant_id=? FOR UPDATE",
            this::mapRow,
            jobId,
            tenant);
    if (rows.isEmpty())
      return new ExportApprovalDecisionResult(
          ExportApprovalDecisionResult.Outcome.NOT_FOUND,
          null,
          null,
          null,
          null,
          null,
          null,
          null,
          null,
          null,
          null,
          null);
    Row row = rows.get(0);
    synchronizeManagedEntity(jobId);
    if (actor.equals(row.owner()))
      return asResult(ExportApprovalDecisionResult.Outcome.SELF_APPROVAL_FORBIDDEN, row);
    if (!fingerprint.equals(row.fingerprint()))
      return asResult(ExportApprovalDecisionResult.Outcome.FINGERPRINT_MISMATCH, row);
    String target = verdict == Verdict.APPROVE ? "APPROVED" : "REJECTED";
    String opposite = verdict == Verdict.APPROVE ? "REJECTED" : "APPROVED";
    if (target.equals(row.approvalState()))
      return asSuccess(ExportApprovalDecisionResult.Outcome.ALREADY_DECIDED, row);
    if (opposite.equals(row.approvalState()))
      return asResult(ExportApprovalDecisionResult.Outcome.OPPOSITE_DECISION, row);
    if (!"QUEUED".equals(row.status()))
      return asResult(ExportApprovalDecisionResult.Outcome.NOT_QUEUED, row);
    if (!"PENDING".equals(row.approvalState()))
      throw new ExportApprovalDecisionInvariantException(
          "approval-decision-illegal-axis: jobId=" + jobId + ", status=" + row.status()
              + ", approvalState=" + row.approvalState());
    if (row.pendingExpired())
      return asResult(ExportApprovalDecisionResult.Outcome.PENDING_EXPIRED, row);
    throw new ExportApprovalDecisionInvariantException(
        "approval-decision-unreachable: jobId=" + jobId + ", status=" + row.status()
            + ", pendingExpired=false");
  }

  /**
   * 200 语义共用装配：首次与同向重试都从同一事务行取完整事实。format 保留原始列值，
   * 未知非 null 值仍属已存储事实；只有 SQL NULL 才产生 FORMAT_MISSING。
   */
  private ExportApprovalDecisionResult asSuccess(
      ExportApprovalDecisionResult.Outcome outcome, Row row) {
    return new ExportApprovalDecisionResult(
        outcome,
        row.status(),
        ApprovalState.valueOf(row.approvalState()),
        row.approvedBy(),
        row.approvedAt(),
        row.approvalValidUntil(),
        row.fingerprint(),
        row.rulesVersion(),
        row.format(),
        row.allowedMaxRows(),
        row.allowedMaxBytes(),
        FactsCompleteness.ofColumns(
            row.fingerprint(),
            row.rulesVersion(),
            row.format(),
            row.allowedMaxRows(),
            row.allowedMaxBytes()));
  }

  /** 非 200 分类：既有状态事实保留给内核调用方，新增展示投影一律 null。 */
  private ExportApprovalDecisionResult asResult(
      ExportApprovalDecisionResult.Outcome outcome, Row row) {
    return new ExportApprovalDecisionResult(
        outcome,
        row.status(),
        row.approvalState() == null ? null : ApprovalState.valueOf(row.approvalState()),
        row.approvedBy(),
        row.approvedAt(),
        row.approvalValidUntil(),
        null,
        null,
        null,
        null,
        null,
        null);
  }
}
