package com.gmweb.queryexecution.approval.decision;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.gmweb.datasource.DataContract.Filter;
import com.gmweb.datasource.DataContract.Operator;
import com.gmweb.datasource.DataContract.Sort;
import com.gmweb.model.Game;
import com.gmweb.model.User;
import com.gmweb.queryexecution.ExecutionContract;
import com.gmweb.repo.GameRepository;
import com.gmweb.repo.UserRepository;
import com.gmweb.routing.RoutingContract;
import com.gmweb.routing.RoutingJson;
import com.gmweb.security.JwtService;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import javax.sql.DataSource;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

/**
 * 审批裁决 HTTP 定向测试的 H2 共用夹具（H20-EXPORT-APPROVAL-HTTP-DECISION-API / R1）。
 *
 * <p>真实过滤器链、真实方法级授权、真实裁决内核与 H2 行；身份用已签发 JWT 安装，不绕过
 * {@code export:approve}。任务行用 JDBC 直插，以便构造 NULL 指纹、缺失事实与 DB 时钟期限。
 */
abstract class AbstractApprovalDecisionHttpTest {

  static final String ACTOR = "approver-a";
  static final String ACTOR_B = "approver-b";
  static final String OWNER = "owner-a";
  static final String VIEWER = "viewer-a";
  static final String FINGERPRINT = "0123456789abcdef".repeat(4);
  static final String OTHER_FINGERPRINT = "fedcba9876543210".repeat(4);
  static final String RULES_VERSION = "rules-v1";
  static final String BASE = "/api/data-platform";
  static final String AUTH = "Authorization";
  static final String TRACE = "X-Trace-Id";

  @Autowired MockMvc mvc;
  @Autowired JwtService jwt;
  @Autowired UserRepository users;
  @Autowired GameRepository games;
  @Autowired RoutingJson routing;
  @Autowired ObjectMapper json;
  @Autowired DataSource dataSource;

  JdbcTemplate jdbc;
  long tenant = 1L;
  long otherTenant;
  long game;
  String actorToken;
  String actorBToken;
  String ownerToken;
  String viewerToken;

  @BeforeEach
  void resetFixture() {
    jdbc = new JdbcTemplate(dataSource);
    jdbc.update("DELETE FROM dataset_execution_jobs");
    jdbc.update("DELETE FROM audit_logs");
    users.deleteAll();
    otherTenant = ensureTenant("approval-decision-http-t2");
    registerUser(ACTOR, "ADMIN", tenant);
    registerUser(ACTOR_B, "ADMIN", tenant);
    registerUser(OWNER, "ADMIN", tenant);
    registerUser(VIEWER, "VIEWER", tenant);
    game = activeGame(tenant);
    actorToken = token(ACTOR);
    actorBToken = token(ACTOR_B);
    ownerToken = token(OWNER);
    viewerToken = token(VIEWER);
  }

  String token(String username) {
    return "Bearer "
        + jwt.issue(users.findByUsernameAndTenantId(username, tenant).orElseThrow());
  }

  long pendingJob(String owner) {
    return insertJob(
        tenant,
        game,
        owner,
        "QUEUED",
        "PENDING",
        Instant.now().plusSeconds(3600),
        FINGERPRINT,
        RULES_VERSION,
        5000L,
        4_000_000L,
        "CSV");
  }

  long insertJob(
      long tenantId,
      long gameId,
      String owner,
      String status,
      String approvalState,
      Instant pendingExpiresAt,
      String fingerprint,
      String rulesVersion,
      Long maxRows,
      Long maxBytes,
      String format) {
    String requestKey = UUID.randomUUID().toString();
    jdbc.update(
        "INSERT INTO dataset_execution_jobs (tenant_id, game_id, owner, question_id,"
            + " question_version, name, request_key, spec_json, policy_stamp, status,"
            + " approval_state, approval_fingerprint, approval_rules_version, allowed_max_rows,"
            + " allowed_max_bytes, format, pending_expires_at, approval_summary_json, created_at)"
            + " VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,NULL, CURRENT_TIMESTAMP)",
        tenantId,
        gameId,
        owner,
        7L,
        3L,
        "审批裁决定向",
        requestKey,
        specJson(),
        "policy-stamp",
        status,
        approvalState,
        fingerprint,
        rulesVersion,
        maxRows,
        maxBytes,
        format,
        pendingExpiresAt == null ? null : Timestamp.from(pendingExpiresAt));
    return jdbc.queryForObject(
        "SELECT id FROM dataset_execution_jobs WHERE request_key=?", Long.class, requestKey);
  }

  int auditCount(String action, long jobId) {
    return jdbc.queryForObject(
        "SELECT COUNT(*) FROM audit_logs WHERE action=? AND target=?",
        Integer.class,
        action,
        Long.toString(jobId));
  }

  int decisionAuditTotal() {
    return jdbc.queryForObject(
        "SELECT COUNT(*) FROM audit_logs WHERE action IN"
            + " ('EXPORT_APPROVAL_APPROVED','EXPORT_APPROVAL_REJECTED')",
        Integer.class);
  }

  MockHttpServletRequestBuilder postJson(String path, String token, String body) {
    MockHttpServletRequestBuilder request =
        post(BASE + path).contentType(MediaType.APPLICATION_JSON);
    if (token != null) request.header(AUTH, token);
    if (body != null) request.content(body);
    return request;
  }

  String body(String fingerprint) {
    return "{\"approvalFingerprint\":\"" + fingerprint + "\"}";
  }

  String specJson() {
    RoutingContract.PreviewRequest definition =
        new RoutingContract.PreviewRequest(
            new RoutingContract.Context(1L, null, null, 3L),
            List.of("player_id", "status"),
            List.of(
                new Filter("status", Operator.EQ, "active"),
                new Filter("player_id", Operator.IN, List.of(101, 202, 303))),
            List.of(new Sort("player_id", false)),
            100);
    return routing.write(
        new ExecutionContract.Spec(
            9L,
            definition,
            new RoutingContract.ExecutionStamp(9L, 11L, 13L, 17L, Map.of("dataset", 2L))));
  }

  private long registerUser(String username, String role, long tenantId) {
    User user = new User();
    user.setUsername(username);
    user.setPassword("test-password");
    user.setRole(role);
    user.setTenantId(tenantId);
    user.setEnabled(true);
    return users.save(user).getId();
  }

  long activeGame(long tenantId) {
    Game row = new Game();
    row.setTenantId(tenantId);
    row.setGameKey(UUID.randomUUID().toString());
    row.setName("approval-decision-game");
    row.setEnabled(true);
    return games.save(row).getId();
  }

  private long ensureTenant(String key) {
    List<Long> ids =
        jdbc.query("SELECT id FROM tenants WHERE tenant_key=?", (rs, index) -> rs.getLong(1), key);
    if (!ids.isEmpty()) return ids.get(0);
    jdbc.update("INSERT INTO tenants (tenant_key, name) VALUES (?,?)", key, key);
    return jdbc.queryForObject("SELECT id FROM tenants WHERE tenant_key=?", Long.class, key);
  }

  void assertNoDecisionAudit(long jobId) {
    assertThat(auditCount("EXPORT_APPROVAL_APPROVED", jobId)).isZero();
    assertThat(auditCount("EXPORT_APPROVAL_REJECTED", jobId)).isZero();
  }
}
