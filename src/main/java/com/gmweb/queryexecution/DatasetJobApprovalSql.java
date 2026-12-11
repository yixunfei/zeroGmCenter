package com.gmweb.queryexecution;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import javax.sql.DataSource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * 审批候选/清扫的数据库方言 SQL 单一来源（H20-EXPORT-APPROVAL-CLAIM-CLEANUP / R1，R5 §9.3）。
 *
 * <p>与已接受 DECISION-CORE/受理门同一方言选择：MySQL 用 UTC_TIMESTAMP(6)，H2 用
 * CURRENT_TIMESTAMP(6)，审批截止一律以数据库时钟为权威谓词，不以 JVM Instant 或读回
 * DATETIME 的客户端时区解释替代。本类只持有 SQL 与窄结果映射，不做事务、不写审计、
 * 不做优先级裁决（裁决归调用方服务）；候选扫描结果不是授权事实，领取授权只在
 * claim 行锁内成立。
 *
 * <p>候选（§9.3）：QUEUED + 审批轴合法（NOT_REQUIRED/APPROVED）+ 当前规则版本 +
 * 非空指纹/行/字节预算 +（NOT_REQUIRED 或有效期未过期），OR 保留 RUNNING 且租约
 * 过期分支；不含 strict 预算谓词（P-6 在 claim 锁内失败终态，不进入候选循环）。
 */
@Component
public class DatasetJobApprovalSql {

  private final JdbcTemplate jdbc;
  private final boolean mysqlDialect;

  public DatasetJobApprovalSql(JdbcTemplate jdbc, DataSource dataSource) {
    this.jdbc = jdbc;
    this.mysqlDialect = probeMysql(dataSource);
  }

  /** §9.3 完整候选：稳定 id 顺序、有限行数；strict 不在候选。 */
  public List<Long> claimableIds(String rulesVersion, int limit) {
    return jdbc.queryForList(
        "SELECT id FROM dataset_execution_jobs WHERE (status='QUEUED'"
            + " AND approval_state IN ('NOT_REQUIRED','APPROVED')"
            + " AND approval_rules_version=?"
            + " AND approval_fingerprint IS NOT NULL"
            + " AND allowed_max_rows IS NOT NULL AND allowed_max_bytes IS NOT NULL"
            + " AND (approval_state='NOT_REQUIRED' OR approval_valid_until>" + clock() + "))"
            + " OR (status='RUNNING' AND lease_until IS NOT NULL AND lease_until<" + clock() + ")"
            + " ORDER BY id" + limitClause(),
        Long.class,
        rulesVersion,
        limit);
  }

  /** A5 扫描：QUEUED+PENDING 且非 NULL 待决期限已到（DB 时钟）。NULL TTL 不超时。 */
  public List<Long> pendingTimeoutIds(int limit) {
    return jdbc.queryForList(
        "SELECT id FROM dataset_execution_jobs WHERE status='QUEUED'"
            + " AND approval_state='PENDING' AND pending_expires_at IS NOT NULL"
            + " AND pending_expires_at<=" + clock() + " ORDER BY id" + limitClause(),
        Long.class,
        limit);
  }

  /**
   * A6 扫描：status=QUEUED 且 ①③②三分支并集（§9.3），跨轮轮转游标 id>afterId。
   * 执行状态谓词落实在扫描 SQL（H20-CLAIM-CLEANUP-SCAN-STATUS-01）：历史终态标记
   * （NOT_REQUIRED+NULL 事实）与 RUNNING（归租约恢复分支）不占扫描名额；锁内重判
   * （{@code cleanupOne} 短事务再验 QUEUED/分支）与轮转语义保持不变。
   */
  public List<Long> staleIds(String rulesVersion, int limit, long afterId) {
    return jdbc.queryForList(
        "SELECT id FROM dataset_execution_jobs WHERE id>? AND status='QUEUED' AND ("
            + branch1Predicate()
            + " OR "
            + branch3Predicate()
            + " OR "
            + branch2Predicate()
            + ") ORDER BY id"
            + limitClause(),
        Long.class,
        afterId,
        rulesVersion,
        limit);
  }

  /** A4 锁内截止谓词：APPROVED 有效期是否已按 DB 时钟过期（须在持有行锁的同一事务内调用）。 */
  public boolean approvedExpired(long jobId) {
    Integer expired =
        jdbc.queryForObject(
            "SELECT CASE WHEN approval_valid_until IS NOT NULL AND approval_valid_until<="
                + clock() + " THEN 1 ELSE 0 END FROM dataset_execution_jobs WHERE id=?",
            Integer.class,
            jobId);
    return expired != null && expired == 1;
  }

  /** DB 时钟当前值（锁内重采用，仅限同事务内比较审批截止）。 */
  public Instant dbNow() {
    Timestamp now = jdbc.queryForObject("SELECT " + clock(), Timestamp.class);
    return now == null ? null : now.toInstant();
  }

  /**
   * §4.5 pending 有界候选页（只读）：租户 + QUEUED + PENDING + 非本人 + keyset 游标 + 可选
   * game 选择过滤，稳定 {@code id ASC}，最多取 {@code limit+1} 行由调用方判定 hasMore。
   * pendingExpired 由 DB 时钟在 SQL 内计算（NULL 期限永不超时），不用 JVM Instant。
   * 不返回 total、不做内存后过滤；行内指纹为完整 64 位（审计用 12 位前缀不在此列）。
   */
  public List<PendingRow> pendingPage(
      long tenant, String actor, long afterId, int limit, Long gameId) {
    String sql =
        "SELECT id, owner, game_id, question_id, name, schedule_id, created_at,"
            + " pending_expires_at, format, allowed_max_rows, allowed_max_bytes,"
            + " approval_fingerprint, approval_rules_version, approval_summary_json,"
            + " CASE WHEN pending_expires_at IS NOT NULL AND pending_expires_at<="
            + clock()
            + " THEN 1 ELSE 0 END AS pending_expired"
            + " FROM dataset_execution_jobs WHERE tenant_id=? AND status='QUEUED'"
            + " AND approval_state='PENDING' AND owner<>? AND id>?"
            + (gameId == null ? "" : " AND game_id=?")
            + " ORDER BY id"
            + limitClause();
    Object[] args =
        gameId == null
            ? new Object[] {tenant, actor, afterId, limit + 1}
            : new Object[] {tenant, actor, afterId, gameId, limit + 1};
    return jdbc.query(sql, this::mapPendingRow, args);
  }

  /** A6 行锁定当前读：含分支裁决所需全部列与审计租户来源。 */
  public ApprovalRow lockApprovalRow(long jobId) {
    List<ApprovalRow> rows =
        jdbc.query(
            "SELECT status, approval_state, approval_rules_version, approval_fingerprint,"
                + " allowed_max_rows, allowed_max_bytes, approval_valid_until, tenant_id, game_id"
                + " FROM dataset_execution_jobs WHERE id=? FOR UPDATE",
            this::mapApprovalRow,
            jobId);
    return rows.isEmpty() ? null : rows.get(0);
  }

  /**
   * A5 条件更新：CANCELLED+'审批待决超时'+finishedAt(DB 时钟)+清租约；审批轴保留 PENDING。
   * 仅更新 1 行才由调用方在同事务写 EXPORT_APPROVAL_PENDING_TIMEOUT。
   */
  public int timeoutPending(long jobId) {
    return jdbc.update(
        "UPDATE dataset_execution_jobs SET status='CANCELLED', failure='审批待决超时',"
            + " finished_at=" + clock() + ", lease_token=NULL, lease_until=NULL"
            + " WHERE id=? AND status='QUEUED' AND approval_state='PENDING'"
            + " AND pending_expires_at IS NOT NULL AND pending_expires_at<=" + clock(),
        jobId);
  }

  /** A6①：规则/事实失效（事实NULL优先于rules_changed由调用方在 detail 区分）。 */
  public int staleFactsOrRules(long jobId, String currentRulesVersion) {
    return jdbc.update(
        "UPDATE dataset_execution_jobs SET status='FAILED',"
            + " failure='审批规则已变化，请重新创建导出', finished_at=" + clock()
            + ", lease_token=NULL, lease_until=NULL"
            + " WHERE id=? AND status='QUEUED' AND " + branch1Predicate(),
        jobId,
        currentRulesVersion);
  }

  /** A6③：APPROVED 有效期 NULL。 */
  public int staleMissingValidity(long jobId) {
    return jdbc.update(
        "UPDATE dataset_execution_jobs SET status='FAILED',"
            + " failure='批准有效期缺失，请重新创建导出', finished_at=" + clock()
            + ", lease_token=NULL, lease_until=NULL"
            + " WHERE id=? AND status='QUEUED' AND " + branch3Predicate(),
        jobId);
  }

  /** A6②：APPROVED 有效期已按 DB 时钟到期。 */
  public int staleExpired(long jobId) {
    return jdbc.update(
        "UPDATE dataset_execution_jobs SET status='FAILED', failure='批准已过期',"
            + " finished_at=" + clock() + ", lease_token=NULL, lease_until=NULL"
            + " WHERE id=? AND status='QUEUED' AND " + branch2Predicate(),
        jobId);
  }

  /** 供审计取行租户（须在已持有该行锁的事务内调用）。 */
  public long[] tenantOf(long jobId) {
    return jdbc.queryForObject(
        "SELECT tenant_id, game_id FROM dataset_execution_jobs WHERE id=?",
        (rs, ignored) -> new long[] {rs.getLong("tenant_id"), rs.getLong("game_id")},
        jobId);
  }

  // ---- 分支谓词（扫描与条件更新共用同一文本，避免谓词漂移；? 为规则版本定位参） ----

  private String branch1Predicate() {
    return "(approval_state IN ('NOT_REQUIRED','APPROVED')"
        + " AND (approval_rules_version IS NULL OR approval_rules_version<>?"
        + " OR approval_fingerprint IS NULL OR allowed_max_rows IS NULL"
        + " OR allowed_max_bytes IS NULL))";
  }

  private String branch3Predicate() {
    return "(approval_state='APPROVED' AND approval_valid_until IS NULL)";
  }

  private String branch2Predicate() {
    return "(approval_state='APPROVED' AND approval_valid_until<=" + clock() + ")";
  }

  private ApprovalRow mapApprovalRow(ResultSet rs, int ignored) throws SQLException {
    Timestamp validUntil = rs.getTimestamp("approval_valid_until");
    return new ApprovalRow(
        rs.getString("status"),
        rs.getString("approval_state"),
        rs.getString("approval_rules_version"),
        rs.getString("approval_fingerprint"),
        (Long) rs.getObject("allowed_max_rows"),
        (Long) rs.getObject("allowed_max_bytes"),
        validUntil == null ? null : validUntil.toInstant(),
        rs.getLong("tenant_id"),
        rs.getLong("game_id"));
  }

  private PendingRow mapPendingRow(ResultSet rs, int ignored) throws SQLException {
    Timestamp created = rs.getTimestamp("created_at");
    Timestamp pending = rs.getTimestamp("pending_expires_at");
    return new PendingRow(
        rs.getLong("id"),
        rs.getString("owner"),
        rs.getLong("game_id"),
        rs.getLong("question_id"),
        rs.getString("name"),
        (Long) rs.getObject("schedule_id"),
        created == null ? null : created.toInstant(),
        pending == null ? null : pending.toInstant(),
        rs.getInt("pending_expired") == 1,
        rs.getString("format"),
        (Long) rs.getObject("allowed_max_rows"),
        (Long) rs.getObject("allowed_max_bytes"),
        rs.getString("approval_fingerprint"),
        rs.getString("approval_rules_version"),
        rs.getString("approval_summary_json"));
  }

  private String clock() {
    return mysqlDialect ? "UTC_TIMESTAMP(6)" : "CURRENT_TIMESTAMP(6)";
  }

  private String limitClause() {
    return mysqlDialect ? " LIMIT ?" : " FETCH FIRST ? ROWS ONLY";
  }

  private static boolean probeMysql(DataSource dataSource) {
    String product;
    try (var connection = dataSource.getConnection()) {
      product = connection.getMetaData().getDatabaseProductName();
    } catch (SQLException e) {
      throw new IllegalStateException("无法识别数据库以选择审批候选SQL方言", e);
    }
    if ("MySQL".equalsIgnoreCase(product)) return true;
    if ("H2".equalsIgnoreCase(product)) return false;
    throw new IllegalStateException("审批候选/清扫不支持数据库: " + product);
  }

  /** A6 锁内当前读结果（快照不裁决类别，裁决由调用方按 ①→③→② 执行）。 */
  record ApprovalRow(
      String status,
      String approvalState,
      String rulesVersion,
      String fingerprint,
      Long allowedMaxRows,
      Long allowedMaxBytes,
      Instant approvalValidUntil,
      long tenantId,
      long gameId) {}

  /** pending 页窄结果：仅 §2.4.3 允许的元数据 + 摘要 + DB 时钟过期判定，不含查询条件/过滤值。 */
  public record PendingRow(
      long id,
      String owner,
      long gameId,
      long questionId,
      String questionName,
      Long scheduleId,
      Instant createdAt,
      Instant pendingExpiresAt,
      boolean pendingExpired,
      String format,
      Long allowedMaxRows,
      Long allowedMaxBytes,
      String fingerprint,
      String rulesVersion,
      String summaryJson) {}
}
