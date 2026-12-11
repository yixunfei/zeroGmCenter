package com.gmweb.web;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.gmweb.model.User;
import com.gmweb.repo.TenantRepository;
import com.gmweb.repo.UserRepository;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.web.servlet.MockMvc;

/** Real JWT/filter/RBAC coverage for the legacy approval decision routes. */
@SpringBootTest(properties = {
    "spring.datasource.url=jdbc:h2:mem:legacy-approval-http;MODE=MySQL;DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=10000",
    "spring.datasource.username=sa", "spring.datasource.password=",
    "spring.jpa.hibernate.ddl-auto=none", "app.data-platform.worker.enabled=false",
    "app.scheduler.enabled=false", "app.platform.worker.fixed-delay-ms=3600000",
    "app.scheduler.fixed-delay-ms=3600000", "app.scheduler.recovery.enabled=false"
})
@AutoConfigureMockMvc(print = org.springframework.boot.test.autoconfigure.web.servlet.MockMvcPrint.NONE)
class LegacyExportApprovalHttpTest {
  @Autowired MockMvc mvc;
  @Autowired ObjectMapper json;
  @Autowired JdbcTemplate jdbc;
  @Autowired PasswordEncoder encoder;
  @Autowired UserRepository users;
  @Autowired TenantRepository tenants;
  private String approver;
  private String viewer;

  @BeforeEach
  void setup() throws Exception {
    jdbc.update("DELETE FROM export_jobs");
    jdbc.update("DELETE FROM audit_logs");
    jdbc.update("DELETE FROM users");
    jdbc.update("DELETE FROM tenants");
    tenant(1L);
    tenant(2L);
    approver = login(user("approver", "APPROVER", 1L));
    viewer = login(user("viewer", "VIEWER", 1L));
  }

  @AfterEach
  void clearContext() {
    com.gmweb.security.TenantContext.clear();
    org.springframework.security.core.context.SecurityContextHolder.clearContext();
  }

  @Test
  void decisionRoutesKeepAuthorizationAndClassifyWithoutSideEffects() throws Exception {
    long pending = row(1L, "PENDING_APPROVAL", "PENDING", "requester");
    expect(post("/api/exports/{id}/approve", pending), null, 401, "AUTH_UNAUTHORIZED");
    expect(post("/api/exports/{id}/approve", pending), viewer, 403, "FORBIDDEN");
    expect(post("/api/exports/{id}/approve", pending + 1000), approver, 404,
        "LEGACY_APPROVAL_NOT_FOUND");
    assertRow(pending, "PENDING_APPROVAL", "PENDING", 0);

    String other = login(user("other-approver", "APPROVER", 2L));
    expect(post("/api/exports/{id}/approve", pending), other, 404, "LEGACY_APPROVAL_NOT_FOUND");
    expect(post("/api/exports/{id}/approve", pending), approver, 200, null);
    expect(post("/api/exports/{id}/reject", pending), approver, 409, "LEGACY_APPROVAL_CONFLICT");
    expect(post("/api/exports/{id}/approve", pending), approver, 200, null);
    assertRow(pending, "PENDING", "APPROVED", 1);

    long own = row(1L, "PENDING_APPROVAL", "PENDING", "approver");
    expect(post("/api/exports/{id}/approve", own), approver, 400, "VALIDATION_ERROR");
    assertRow(own, "PENDING_APPROVAL", "PENDING", 0);
    long expired = row(1L, "REJECTED", "EXPIRED", "requester");
    Instant expiredBefore = timestamp(expired, "updated_at");
    expect(post("/api/exports/{id}/approve", expired), approver, 200, null);
    expect(post("/api/exports/{id}/reject", expired), approver, 200, null);
    assertThat(timestamp(expired, "updated_at")).isEqualTo(expiredBefore);
    long inconsistent = row(1L, "PENDING_APPROVAL", "NOT_REQUIRED", "requester");
    expect(post("/api/exports/{id}/reject", inconsistent), approver, 500,
        "LEGACY_APPROVAL_STATE_INCONSISTENT");
    assertRow(inconsistent, "PENDING_APPROVAL", "NOT_REQUIRED", 0);
  }

  @Test
  void firstDecisionUsesExistingEnvelopeAndDoesNotChangeReadOrDownloadErrors() throws Exception {
    long pending = row(1L, "PENDING_APPROVAL", "PENDING", null);
    mvc.perform(post("/api/exports/{id}/approve", pending).header("Authorization", "Bearer " + approver))
        .andExpect(status().isOk()).andExpect(jsonPath("$.success").value(true))
        .andExpect(jsonPath("$.message").value("OK"))
        .andExpect(jsonPath("$.data.approvalState").value("APPROVED"))
        .andExpect(jsonPath("$.data.approvalDecidedAt").isString());
    expect(post("/api/exports/{id}/reject", pending), approver, 409, "LEGACY_APPROVAL_CONFLICT");
    expect(get("/api/exports/{id}", pending + 2000), viewer, 400, "VALIDATION_ERROR");
    expect(get("/api/exports/download").param("token", "not-a-token"), viewer, 400,
        "VALIDATION_ERROR");
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM audit_logs WHERE action IN "
        + "('EXPORT_APPROVED','EXPORT_REJECTED')", Integer.class)).isEqualTo(1);
  }

  private void expect(org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder request,
      String token, int http, String code) throws Exception {
    if (token != null) request.header("Authorization", "Bearer " + token);
    var result = mvc.perform(request).andExpect(status().is(http));
    if (code != null) result.andExpect(jsonPath("$.error.code").value(code))
        .andExpect(jsonPath("$.success").value(false));
  }

  private Instant timestamp(long id, String column) {
    java.sql.Timestamp value = jdbc.queryForObject(
        "SELECT " + column + " FROM export_jobs WHERE id=?", java.sql.Timestamp.class, id);
    return value == null ? null : value.toInstant();
  }

  private void assertRow(long id, String status, String state, int audits) {
    Map<String, Object> row = jdbc.queryForMap(
        "SELECT status,approval_state,approval_decided_at,updated_at FROM export_jobs WHERE id=?", id);
    assertThat(row).containsEntry("STATUS", status).containsEntry("APPROVAL_STATE", state);
    if (audits == 0) assertThat(row.get("APPROVAL_DECIDED_AT")).isNull();
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM audit_logs WHERE action IN "
        + "('EXPORT_APPROVED','EXPORT_REJECTED') AND detail=?", Integer.class,
        "exportJobId=" + id)).isEqualTo(audits);
  }

  private long row(long tenant, String status, String state, String requester) {
    Instant now = Instant.now();
    jdbc.update("INSERT INTO export_jobs(tenant_id,query_key,query_json,format,status,"
        + "requested_by,approval_state,created_at,updated_at) VALUES(?,?,?,?,?,?,?,?,?)",
        tenant, "private-query-" + idSuffix(), "secret-spec", "CSV", status, requester, state,
        java.sql.Timestamp.from(now), java.sql.Timestamp.from(now));
    return jdbc.queryForObject("SELECT MAX(id) FROM export_jobs", Long.class);
  }

  private void tenant(long id) {
    Instant now = Instant.now();
    jdbc.update("INSERT INTO tenants(id,tenant_key,name,status,created_at,timezone,locale,"
        + "currency,data_region,plan_key,lifecycle_state,version) VALUES(?,?,?,?,?,?,?,?,?,?,?,?)",
        id, "legacy-http-" + id, "Legacy HTTP " + id, "ACTIVE", java.sql.Timestamp.from(now),
        "UTC", "en", "USD", "default", "COMMUNITY", "ACTIVE", 0L);
  }

  private User user(String name, String role, long tenant) {
    User user = new User();
    user.setUsername(name);
    user.setPassword(encoder.encode("legacy-http-test-password"));
    user.setRole(role);
    user.setTenantId(tenant);
    user.setEnabled(true);
    return users.save(user);
  }

  private String login(User user) throws Exception {
    String response = mvc.perform(post("/api/auth/login").contentType(MediaType.APPLICATION_JSON)
        .content(json.writeValueAsString(Map.of("username", user.getUsername(),
            "password", "legacy-http-test-password"))))
        .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
    return json.readTree(response).path("data").path("token").asText();
  }

  private static String idSuffix() {
    return UUID.randomUUID().toString().substring(0, 8);
  }
}
