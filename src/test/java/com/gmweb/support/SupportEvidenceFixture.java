package com.gmweb.support;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.JsonNode;
import com.gmweb.model.*;
import com.gmweb.repo.*;
import com.gmweb.security.TenantContext;
import com.gmweb.service.PageAttachmentService;
import com.gmweb.service.WorkflowService;
import com.gmweb.web.OperationExceptionHandler;
import java.util.*;
import java.util.concurrent.*;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

/** Original ticket HTTP fixtures, plus exact byte and cross-thread evidence operations. */
abstract class SupportEvidenceFixture extends SupportTicketHttpTest {
  @Autowired SupportTicketEvidence evidence;
  @Autowired SupportEvidenceController evidenceController;
  @Autowired PageAttachmentService pageAttachments;
  @Autowired SupportTicketWorkflows supportWorkflows;
  @Autowired WorkflowService workflows;
  @Autowired TenantMemberRepository members;
  @Autowired MemberRoleAssignmentRepository assignments;
  @Autowired ResourceScopeRepository scopes;
  @Autowired SupportTicketAccess ticketAccess;
  @Autowired SupportTicketStore ticketStore;
  @Autowired SupportEvidenceStore evidenceStore;
  @Autowired com.gmweb.service.AuditService audit;
  @Autowired org.springframework.transaction.PlatformTransactionManager transactionManager;

  @BeforeEach void evidenceFixture() {
    mvc = MockMvcBuilders.standaloneSetup(controller, evidenceController).setControllerAdvice(new OperationExceptionHandler()).build();
  }

  String ticket(String key) {
    return service.create(new SupportTicketRequests.Create(Long.toString(player.getId()), null, null,
        "文件证据工单", "保留原始反馈"), key).ticket().id();
  }
  static byte[] bytes(int size) { byte[] bytes = new byte[size]; for (int i = 0; i < size; i++) bytes[i] = (byte) (i * 17); return bytes; }
  static MockMultipartFile file(byte[] bytes) { return new MockMultipartFile("file", "原始证据.bin", "application/octet-stream", bytes); }
  SupportTicketRequests.Evidence form(String version) { return new SupportTicketRequests.Evidence(version, "玩家补充的原始材料"); }
  ResultActions uploadRequest(String ticket, MockMultipartFile file, String version, String key) throws Exception {
    return mvc.perform(multipart("/api/support-tickets/" + ticket + "/evidence").file(file)
        .param("expectedVersion", version).param("caption", "玩家补充的原始材料").header("Idempotency-Key", key));
  }
  JsonNode uploaded(String ticket, MockMultipartFile file, String version, String key) throws Exception {
    return json.readTree(uploadRequest(ticket, file, version, key).andExpect(status().isCreated()).andReturn().getResponse().getContentAsByteArray()).path("data");
  }
  String contentPath(String ticket, String evidenceId) { return "/api/support-tickets/" + ticket + "/evidence/" + evidenceId + "/content"; }
  void authentication(String name, long targetTenant) {
    TenantContext.set(targetTenant);
    var auth = new UsernamePasswordAuthenticationToken(name, "unused", List.of()); auth.setDetails(targetTenant);
    SecurityContextHolder.getContext().setAuthentication(auth);
  }
  void revoke(String key) { jdbc.update("DELETE FROM role_permissions WHERE role_id=? AND permission_id=?", role, permissions.findByPermissionKeyAndEnabledTrue(key).orElseThrow().getId()); }
  void grant(String key) { var grant = new RolePermission(); grant.setRoleId(role); grant.setPermissionId(permissions.findByPermissionKeyAndEnabledTrue(key).orElseThrow().getId()); grants.saveAndFlush(grant); }
  long used() { var rows = jdbc.queryForList("SELECT stored_bytes FROM support_evidence_budgets WHERE tenant_id=?", Long.class, tenant); return rows.isEmpty() ? 0 : rows.get(0); }
  int files() { return jdbc.queryForObject("SELECT COUNT(*) FROM support_ticket_evidence WHERE tenant_id=?", Integer.class, tenant); }
  void dropAuditGuard(String name) throws Exception {
    try (var connection = jdbc.getDataSource().getConnection()) {
      jdbc.execute("ALTER TABLE audit_logs DROP " + (connection.getMetaData().getDatabaseProductName().equals("MySQL") ? "CHECK" : "CONSTRAINT") + " " + name);
    }
  }
  static Throwable outcome(Callable<?> work) throws Exception { try { work.call(); return null; } catch (RuntimeException failure) { return failure; } }
  List<Object> race(Callable<?> first, Callable<?> second) throws Exception {
    var pool = Executors.newFixedThreadPool(2); var ready = new CyclicBarrier(2); List<Future<Object>> futures = new ArrayList<>();
    try {
      for (var work : List.of(first, second)) futures.add(pool.submit(() -> {
        authentication(actor, tenant);
        try { ready.await(10, TimeUnit.SECONDS); return work.call(); } finally { TenantContext.clear(); SecurityContextHolder.clearContext(); }
      }));
      return Arrays.asList(futures.get(0).get(20, TimeUnit.SECONDS), futures.get(1).get(20, TimeUnit.SECONDS));
    } finally { pool.shutdownNow(); assertThat(pool.awaitTermination(10, TimeUnit.SECONDS)).isTrue(); }
  }
}
