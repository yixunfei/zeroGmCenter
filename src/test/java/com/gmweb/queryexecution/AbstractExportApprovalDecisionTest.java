package com.gmweb.queryexecution;

import com.gmweb.model.User;
import com.gmweb.queryexecution.ExportApprovalDecisionCommand.Verdict;
import com.gmweb.queryexecution.approval.ApprovalState;
import com.gmweb.repo.UserRepository;
import com.gmweb.security.TenantContext;
import com.gmweb.service.AuditService;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.mock.mockito.SpyBean;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.core.Authentication;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * 裁决定向测试共享 fixture（H2 组件定向与 MySQL 关键正反例共用）。
 *
 * <p>fixture 直接以 JPA/SQL 构造审批行，不接生产受理；worker 禁用；身份通过已验证
 * Authentication + TenantContext 安装（tenant/actor 不经请求参数传递）。并发场景用
 * 真实独立事务线程 + 屏障交错，不以顺序调用冒充并发。
 */
abstract class AbstractExportApprovalDecisionTest {

  static final String FINGERPRINT = "0123456789abcdef".repeat(4);
  static final String OTHER_FINGERPRINT = "fedcba9876543210".repeat(4);
  static final long TTL_SECONDS = 3600L;

  @Autowired ExportApprovalDecisionService service;
  @Autowired DatasetJobRepository jobs;
  @Autowired DatasetJobStore store;
  @Autowired UserRepository users;
  @Autowired JdbcTemplate jdbc;
  @SpyBean AuditService audit;

  @BeforeEach
  void cleanTables() {
    jdbc.update("DELETE FROM audit_logs");
    jobs.deleteAll();
    users.deleteAll();
  }

  @AfterEach
  void clearContext() {
    SecurityContextHolder.clearContext();
    TenantContext.clear();
  }

  /** 以已验证安全上下文安装身份；不向裁决命令传递租户/actor。 */
  final void login(String username, long tenantId) {
    Authentication authentication =
        new UsernamePasswordAuthenticationToken(username, null, List.of());
    ((UsernamePasswordAuthenticationToken) authentication).setDetails(tenantId);
    SecurityContextHolder.getContext().setAuthentication(authentication);
    TenantContext.set(tenantId);
  }

  final long registerUser(String username, String role, long tenantId) {
    User user = new User();
    user.setUsername(username);
    user.setPassword("test-password");
    user.setRole(role);
    user.setTenantId(tenantId);
    return users.save(user).getId();
  }

  final long secondTenant() {
    List<Long> ids =
        jdbc.query(
            "SELECT id FROM tenants WHERE tenant_key='decision-test-t2'",
            (rs, i) -> rs.getLong(1));
    if (!ids.isEmpty()) return ids.get(0);
    jdbc.update(
        "INSERT INTO tenants (tenant_key, name) VALUES ('decision-test-t2', 'decision-test-t2')");
    return jdbc.queryForObject(
        "SELECT id FROM tenants WHERE tenant_key='decision-test-t2'", Long.class);
  }

  /** QUEUED+PENDING 待决行；pendingExpiresAt 为 null 表示待决期限 NULL。 */
  final long newPendingJob(String owner, Instant pendingExpiresAt) {
    DatasetJob job = new DatasetJob();
    job.setTenantId(1L);
    job.setGameId(1L);
    job.setOwner(owner);
    job.setQuestionId(1L);
    job.setQuestionVersion(1L);
    job.setName("decision-core");
    job.setRequestKey(UUID.randomUUID().toString());
    job.setSpecJson("{\"q\":1}");
    job.setPolicyStamp("stamp-v1");
    job.setStatus("QUEUED");
    job.setApprovalState(ApprovalState.PENDING);
    job.setApprovalFingerprint(FINGERPRINT);
    job.setApprovalRulesVersion("rules-test-v1");
    job.setAllowedMaxRows(5000L);
    job.setAllowedMaxBytes(4_000_000L);
    job.setFormat("CSV");
    job.setPendingExpiresAt(pendingExpiresAt);
    return jobs.saveAndFlush(job).getId();
  }

  final DatasetJob row(long id) {
    return jobs.findById(id).orElseThrow();
  }

  final int auditCount(String action, long jobId) {
    return jdbc.queryForObject(
        "SELECT COUNT(*) FROM audit_logs WHERE action=? AND target=?",
        Integer.class,
        action,
        Long.toString(jobId));
  }

  final int decisionAuditTotal() {
    return jdbc.queryForObject(
        "SELECT COUNT(*) FROM audit_logs WHERE action IN ('EXPORT_APPROVAL_APPROVED','EXPORT_APPROVAL_REJECTED')",
        Integer.class);
  }

  /** 用数据库时钟构造相对期限；offsetSeconds 可为负（过去）或正（未来）。 */
  final void setPendingDeadlineByDbClock(long jobId, long offsetSeconds) {
    jdbc.update(deadlineSql(), offsetSeconds, jobId);
  }

  private String deadlineSql() {
    return mysql()
        ? "UPDATE dataset_execution_jobs SET pending_expires_at=DATE_ADD(UTC_TIMESTAMP(6), INTERVAL ? SECOND) WHERE id=?"
        : "UPDATE dataset_execution_jobs SET pending_expires_at=DATEADD('SECOND', ?, CURRENT_TIMESTAMP(6)) WHERE id=?";
  }

  /** 以数据库时钟构造活动租约，供拒绝裁决的清租约断言。 */
  final void setLeaseByDbClock(long id) {
    jdbc.update(
        mysql()
            ? "UPDATE dataset_execution_jobs SET lease_token='lease-token', lease_until=DATE_ADD(UTC_TIMESTAMP(6), INTERVAL 120 SECOND) WHERE id=?"
            : "UPDATE dataset_execution_jobs SET lease_token='lease-token', lease_until=DATEADD('SECOND', 120, CURRENT_TIMESTAMP(6)) WHERE id=?",
        id);
  }

  final boolean mysql() {
    return isMysqlProduct();
  }

  private boolean isMysqlProduct() {
    try (var connection = jdbc.getDataSource().getConnection()) {
      return "MySQL".equalsIgnoreCase(connection.getMetaData().getDatabaseProductName());
    } catch (Exception e) {
      throw new IllegalStateException(e);
    }
  }

  /** 真实并发交错：每线程独立登录（独立事务与 ThreadLocal 上下文），屏障同步后同时裁决。 */
  final List<ExportApprovalDecisionResult> decideConcurrently(
      List<String> usernames, List<Verdict> verdicts, long jobId) throws Exception {
    if (usernames.size() != verdicts.size()) throw new IllegalArgumentException("size mismatch");
    CyclicBarrier barrier = new CyclicBarrier(usernames.size());
    ExecutorService pool = Executors.newFixedThreadPool(usernames.size());
    try {
      java.util.ArrayList<Future<ExportApprovalDecisionResult>> futures = new java.util.ArrayList<>();
      for (int i = 0; i < usernames.size(); i++) {
        final String username = usernames.get(i);
        final Verdict verdict = verdicts.get(i);
        futures.add(
            pool.submit(
                (Callable<ExportApprovalDecisionResult>)
                    () -> {
                      login(username, 1L);
                      barrier.await(10, TimeUnit.SECONDS);
                      return service.decide(
                          new ExportApprovalDecisionCommand(jobId, verdict, FINGERPRINT));
                    }));
      }
      java.util.ArrayList<ExportApprovalDecisionResult> results = new java.util.ArrayList<>();
      for (Future<ExportApprovalDecisionResult> future : futures) results.add(future.get(30, TimeUnit.SECONDS));
      return results;
    } finally {
      pool.shutdownNow();
    }
  }

  /** 基线事实断言：F-1..F-11 冻结列在裁决后不变。 */
  final void assertFrozenFactsUnchanged(DatasetJob read) {
    assertThat(read.getSpecJson()).isEqualTo("{\"q\":1}");
    assertThat(read.getPolicyStamp()).isEqualTo("stamp-v1");
    assertThat(read.getApprovalFingerprint()).isEqualTo(FINGERPRINT);
    assertThat(read.getApprovalRulesVersion()).isEqualTo("rules-test-v1");
    assertThat(read.getAllowedMaxRows()).isEqualTo(5000L);
    assertThat(read.getAllowedMaxBytes()).isEqualTo(4_000_000L);
    assertThat(read.getFormat()).isEqualTo("CSV");
    assertThat(read.getOwner()).isEqualTo("owner");
  }
}
