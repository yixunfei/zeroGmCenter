package com.gmweb.queryexecution;

import com.gmweb.model.User;
import com.gmweb.queryexecution.approval.ApprovalState;
import com.gmweb.repo.UserRepository;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;

/**
 * H20-EXPORT-APPROVAL-CLAIM-CLEANUP / R1 定向 H2 测试基类（D01）。
 *
 * <p>夹具纪律：直接构造合法冻结行（数据库事实），不经生产受理入口——生产受理入口在字节
 * UNKNOWN 下 NOT_REQUIRED 不可达（ADMISSION-WIRING 既有结论），NOT_REQUIRED 正例只能显式
 * 构造；PENDING/裁决链交互则沿用已接受 ExportApprovalDecisionService。规则版本与
 * src/test/resources/application.properties 的 policy-test-v1 一致（规则版本失败关闭的
 * 单一来源）。审批截止断言一律以数据库时钟谓词表达（±秒级余量），不用客户端时区解释。
 */
@SpringBootTest(properties = {
    "spring.datasource.url=jdbc:h2:mem:export-approval-claim-cleanup;MODE=MySQL;DB_CLOSE_DELAY=-1",
    "app.auth.rate-limit=1000",
    "app.data-platform.worker.enabled=false",
    "app.data-platform.export.max-rows=500",
    "app.data-platform.export.daily-rows=600",
    "app.data-platform.export.max-bytes=4096",
    "app.platform.query.approval-approved-ttl-seconds=3600"})
abstract class AbstractExportApprovalClaimCleanupTest {
  static final String RULES = "policy-test-v1";
  static final String FINGERPRINT = "0123456789abcdef".repeat(4);
  static final String OWNER = "claim-cleanup-owner";

  @Autowired DatasetJobRepository jobs;
  @Autowired JdbcTemplate jdbc;
  @Autowired PasswordEncoder encoder;
  @Autowired UserRepository users;
  @Autowired ExportApprovalDecisionService decisions;

  @BeforeEach void cleanApprovalClaimTables() {
    jdbc.update("delete from audit_logs");
    jdbc.update("delete from dataset_export_usage");
    jobs.deleteAll();
  }

  /** 合法冻结 QUEUED 行：事实/规则/有效期全量可控；validUntil 仅 APPROVED 使用。 */
  final long frozenJob(
      ApprovalState state, String rulesVersion, Long rows, Long bytes, Instant validUntil) {
    DatasetJob job = new DatasetJob();
    job.setTenantId(1L);
    job.setGameId(1L);
    job.setOwner(OWNER);
    job.setQuestionId(1L);
    job.setQuestionVersion(1L);
    job.setName("claim-cleanup");
    job.setRequestKey(UUID.randomUUID().toString());
    job.setSpecJson("{\"q\":1}");
    job.setPolicyStamp("stamp-v1");
    job.setStatus("QUEUED");
    job.setApprovalState(state);
    job.setApprovalFingerprint(FINGERPRINT);
    job.setApprovalRulesVersion(rulesVersion);
    job.setAllowedMaxRows(rows);
    job.setAllowedMaxBytes(bytes);
    job.setFormat("CSV");
    job.setApprovalValidUntil(validUntil);
    return jobs.saveAndFlush(job).getId();
  }

  final long pendingJob(Instant pendingExpiresAt) {
    long id = frozenJob(ApprovalState.PENDING, RULES, 5000L, 4_000_000L, null);
    jdbc.update(
        "update dataset_execution_jobs set pending_expires_at=? where id=?",
        pendingExpiresAt == null ? null : Timestamp.from(pendingExpiresAt),
        id);
    return id;
  }

  final Map<String, Object> row(long id) {
    return jdbc.queryForMap(
        "select status, failure, finished_at, lease_token, lease_until, approval_state,"
            + " approval_valid_until, allowed_max_rows, allowed_max_bytes, attempts"
            + " from dataset_execution_jobs where id=?",
        id);
  }

  final long auditCount(String action) {
    return jdbc.queryForObject(
        "select count(*) from audit_logs where action=?", Long.class, action);
  }

  final String auditDetail(String action, long target) {
    return jdbc.queryForObject(
        "select detail from audit_logs where action=? and target=?",
        String.class,
        action,
        Long.toString(target));
  }

  final String registerUser(String role) {
    User user = new User();
    String username = "claim-cleanup-" + UUID.randomUUID();
    user.setUsername(username);
    user.setPassword(encoder.encode("claim-cleanup-password"));
    user.setRole(role);
    user.setTenantId(1L);
    users.save(user);
    return username;
  }

  /** 以指定用户直连已接受裁决链（后台线程上下文），调用后恢复线程安全/租户上下文。 */
  final ExportApprovalDecisionResult decideAs(
      String actor, long jobId, ExportApprovalDecisionCommand.Verdict verdict) {
    var authentication =
        new org.springframework.security.authentication.UsernamePasswordAuthenticationToken(
            actor, null, java.util.List.of());
    authentication.setDetails(1L);
    org.springframework.security.core.context.SecurityContextHolder.getContext()
        .setAuthentication(authentication);
    com.gmweb.security.TenantContext.set(1L);
    try {
      return decisions.decide(new ExportApprovalDecisionCommand(jobId, verdict, FINGERPRINT));
    } finally {
      org.springframework.security.core.context.SecurityContextHolder.clearContext();
      com.gmweb.security.TenantContext.clear();
    }
  }
}
