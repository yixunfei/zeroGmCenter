package com.gmweb.support;

import static org.assertj.core.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import com.gmweb.model.*;
import com.gmweb.security.TenantContext;
import com.gmweb.web.OperationConflictException;
import java.io.ByteArrayInputStream;
import java.time.Instant;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.ContentDisposition;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.security.access.AccessDeniedException;

@SpringBootTest(properties = {"spring.datasource.url=jdbc:h2:mem:support-evidence;MODE=MySQL;DB_CLOSE_DELAY=-1",
    "app.worker.scheduling.enabled=false", "app.support-evidence.max-bytes=64", "app.support-evidence.max-files-per-ticket=2",
    "app.support-evidence.max-ticket-bytes=96", "app.support-evidence.max-tenant-bytes=128"})
class SupportTicketEvidenceTest extends SupportEvidenceFixture {
  @Test void arbitraryOriginalBytesAndUnicodeFilenameRoundTripWithPrivateDownloadHeaders() throws Exception {
    String ticket = ticket("evidence-ticket-001"); byte[] original = bytes(40);
    var upload = uploaded(ticket, new MockMultipartFile("file", "C:\\fakepath\\证据 \"原文\".bin", "text/html", original), "0", "evidence-upload-001");
    var saved = upload.path("evidence"); String id = saved.path("id").asText();
    assertThat(saved.path("filename").asText()).isEqualTo("证据 \"原文\".bin");
    assertThat(saved.path("sha256").asText()).isEqualTo(SupportEvidencePolicy.sha256(original));
    var response = mvc.perform(get(contentPath(ticket, id))).andExpect(status().isOk()).andExpect(header().string("Cache-Control", "no-store"))
        .andExpect(header().string("X-Content-Type-Options", "nosniff")).andExpect(content().contentType(MediaType.APPLICATION_OCTET_STREAM))
        .andExpect(content().bytes(original)).andReturn().getResponse();
    assertThat(ContentDisposition.parse(response.getHeader("Content-Disposition")).getFilename()).isEqualTo("证据 \"原文\".bin");
    assertThat(response.getHeader("X-Content-SHA256")).isEqualTo(saved.path("sha256").asText());
    var list = mvc.perform(get("/api/support-tickets/" + ticket + "/evidence")).andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
    assertThat(list).doesNotContain("requestHash", "actorId", "\"content\"");
    assertThat(evidence.list(ticket, "0", 20).limits().maxFileBytes()).isEqualTo(64);
    assertThat(service.detail(ticket).ticket().version()).isEqualTo("1"); assertThat(service.detail(ticket).ticket().status()).isEqualTo("OPEN");
    assertThat(service.entries(ticket, "0", 20).items()).isEmpty(); assertThat(used()).isEqualTo(40);
  }

  @Test void sameContentReplayDoesNotConsumeFullCapacityOrRequireTheOldTicketVersion() {
    String ticket = ticket("evidence-ticket-001");
    var first = evidence.upload(ticket, form("0"), file(bytes(48)), "evidence-upload-001");
    evidence.upload(ticket, form("1"), file(bytes(48)), "evidence-upload-002");
    assertThat(evidence.upload(ticket, form("0"), file(bytes(48)), "evidence-upload-001").evidence().id()).isEqualTo(first.evidence().id());
    assertThatThrownBy(() -> evidence.upload(ticket, form("0"), file(bytes(47)), "evidence-upload-001")).isInstanceOf(OperationConflictException.class);
    assertThatThrownBy(() -> evidence.upload(ticket, new SupportTicketRequests.Evidence("0", "其他说明"), file(bytes(48)), "evidence-upload-001")).isInstanceOf(OperationConflictException.class);
    assertThatThrownBy(() -> evidence.upload(ticket, form("2"), file(bytes(1)), "evidence-upload-003")).hasMessageContaining("工单证据");
    var page = evidence.list(ticket, "0", 1); assertThat(page.items()).hasSize(1); assertThat(page.nextAfter()).isNotNull();
    assertThat(evidence.list(ticket, page.nextAfter(), 1).items().get(0).id()).isEqualTo(first.evidence().id());
    assertThat(files()).isEqualTo(2); assertThat(used()).isEqualTo(96); assertThat(service.detail(ticket).ticket().version()).isEqualTo("2");
  }

  @Test void loweredLimitsApplyToNewUploadsWhileAnAcceptedRequestCanStillReplay() {
    String ticket = ticket("evidence-ticket-001");
    var first = evidence.upload(ticket, form("0"), file(bytes(48)), "evidence-upload-001");
    var changedPolicy = new SupportEvidencePolicy(1, 2, 96, 128);
    var nextDeployment = new SupportTicketEvidence(ticketAccess, ticketStore, evidenceStore, changedPolicy, audit, json);
    var transaction = new org.springframework.transaction.support.TransactionTemplate(transactionManager);
    transaction.setIsolationLevel(org.springframework.transaction.TransactionDefinition.ISOLATION_READ_COMMITTED);
    var replay = transaction.execute(status -> nextDeployment.upload(ticket, form("0"), file(bytes(48)), "evidence-upload-001"));
    assertThat(replay.evidence().id()).isEqualTo(first.evidence().id());
    assertThatThrownBy(() -> transaction.execute(status -> nextDeployment.upload(ticket, form("1"), file(bytes(48)), "evidence-upload-002")))
        .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("单文件");
    assertThat(files()).isEqualTo(1); assertThat(used()).isEqualTo(48); assertThat(service.detail(ticket).ticket().version()).isEqualTo("1");
  }

  @Test void malformedDuplicateAndUnboundedMultipartRequestsAreRejectedWithoutState() throws Exception {
    String ticket = ticket("evidence-ticket-001"); String path = "/api/support-tickets/" + ticket + "/evidence";
    mvc.perform(multipart(path).file(file(bytes(8))).param("expectedVersion", "0").param("caption", "说明").param("actor", "spoofed")
        .header("Idempotency-Key", "evidence-upload-001")).andExpect(status().isBadRequest());
    mvc.perform(multipart(path).file(file(bytes(8))).file(file(bytes(8))).param("expectedVersion", "0").param("caption", "说明")
        .header("Idempotency-Key", "evidence-upload-001")).andExpect(status().isBadRequest());
    mvc.perform(multipart(path).file(file(bytes(8))).param("expectedVersion", "0", "0").param("caption", "说明")
        .header("Idempotency-Key", "evidence-upload-001")).andExpect(status().isBadRequest());
    mvc.perform(multipart(path).file(file(bytes(8))).param("expectedVersion", "0").param("caption", "说明", "重复")
        .header("Idempotency-Key", "evidence-upload-001")).andExpect(status().isBadRequest());
    for (MockMultipartFile invalid : List.of(file(new byte[0]), file(bytes(65)), new MockMultipartFile("file", "bad\r\nname.bin", "text/plain", bytes(1)),
        new MockMultipartFile("file", "x".repeat(201), "text/plain", bytes(1)), new MockMultipartFile("file", "mismatch.bin", "text/plain", bytes(10)) {
          @Override public long getSize() { return 11; }
        }, new MockMultipartFile("file", "hard-limit.bin", "text/plain", bytes(1)) {
          @Override public java.io.InputStream getInputStream() { return new ByteArrayInputStream(new byte[8 * 1024 * 1024 + 1]); }
        })) uploadRequest(ticket, invalid, "0", "evidence-upload-001").andExpect(status().isBadRequest());
    for (String version : List.of("01", "-1", "9223372036854775808")) uploadRequest(ticket, file(bytes(1)), version, "evidence-upload-001").andExpect(status().isBadRequest());
    assertThat(files()).isZero(); assertThat(used()).isZero(); assertThat(service.detail(ticket).ticket().version()).isEqualTo("0");
  }

  @Test void readOnlyCanDownloadButCurrentRevocationAndOffboardingDenyEveryRead() throws Exception {
    String ticket = ticket("evidence-ticket-001"); var saved = evidence.upload(ticket, form("0"), file(bytes(8)), "evidence-upload-001");
    revoke("support:write"); mvc.perform(get(contentPath(ticket, saved.evidence().id()))).andExpect(status().isOk());
    uploadRequest(ticket, file(bytes(8)), "1", "evidence-upload-002").andExpect(status().isForbidden());
    revoke("support:read"); mvc.perform(get(contentPath(ticket, saved.evidence().id()))).andExpect(status().isForbidden());
    mvc.perform(get("/api/support-tickets/" + ticket + "/evidence")).andExpect(status().isForbidden());
    grant("workflow:read");
    mvc.perform(get(contentPath(ticket, saved.evidence().id()))).andExpect(status().isForbidden());
    grant("support:read");
    var user = users.findByUsernameAndTenantId(actor, tenant).orElseThrow();
    user.setEnabled(false); users.saveAndFlush(user);
    mvc.perform(get(contentPath(ticket, saved.evidence().id()))).andExpect(status().isForbidden());
    user.setEnabled(true); users.saveAndFlush(user);
    var member = new TenantMember(); member.setTenantId(tenant); member.setUserId(user.getId()); member = members.saveAndFlush(member);
    var scope = scopes.findByTenantIdAndScopeTypeAndScopeKeyAndEnabledTrue(tenant, "TENANT", "*").orElseGet(() -> {
      var value = new ResourceScope(); value.setTenantId(tenant); value.setScopeType("TENANT"); value.setScopeKey("*"); return scopes.saveAndFlush(value);
    });
    var assignment = new MemberRoleAssignment(); assignment.setTenantMemberId(member.getId()); assignment.setRoleId(role); assignment.setScopeId(scope.getId()); assignments.saveAndFlush(assignment);
    mvc.perform(get(contentPath(ticket, saved.evidence().id()))).andExpect(status().isOk());
    member.setExpiresAt(Instant.now().minusSeconds(60)); members.saveAndFlush(member);
    assertThatThrownBy(() -> evidence.download(ticket, saved.evidence().id())).isInstanceOf(AccessDeniedException.class);
    member.setExpiresAt(null); member.setOffboardedAt(Instant.now()); members.saveAndFlush(member);
    assertThatThrownBy(() -> evidence.list(ticket, "0", 20)).isInstanceOf(AccessDeniedException.class);
    assertThat(files()).isEqualTo(1); assertThat(used()).isEqualTo(8);
  }

  @Test void gameScopedSupportGrantCannotReadOrUploadTenantEvidence() throws Exception {
    String ticket = ticket("evidence-ticket-001"); var saved = evidence.upload(ticket, form("0"), file(bytes(8)), "evidence-upload-001");
    var member = new TenantMember(); member.setTenantId(tenant); member.setUserId(users.findByUsernameAndTenantId(actor, tenant).orElseThrow().getId()); member = members.saveAndFlush(member);
    var scope = new ResourceScope(); scope.setTenantId(tenant); scope.setScopeType("GAME"); scope.setScopeKey(Long.toString(System.nanoTime())); scope = scopes.saveAndFlush(scope);
    var assignment = new MemberRoleAssignment(); assignment.setTenantMemberId(member.getId()); assignment.setRoleId(role); assignment.setScopeId(scope.getId()); assignments.saveAndFlush(assignment);
    TenantContext.setGame(Long.parseLong(scope.getScopeKey()));
    mvc.perform(get(contentPath(ticket, saved.evidence().id()))).andExpect(status().isForbidden());
    uploadRequest(ticket, file(bytes(8)), "1", "evidence-upload-002").andExpect(status().isForbidden());
    assertThat(files()).isEqualTo(1); assertThat(used()).isEqualTo(8);
  }

  @Test void foreignTenantAndAnotherTicketCannotUseAFileIdAsReadAuthority() throws Exception {
    String ticket = ticket("evidence-ticket-001"), other = ticket("evidence-ticket-002");
    var saved = evidence.upload(ticket, form("0"), file(bytes(8)), "evidence-upload-001");
    mvc.perform(get(contentPath(other, saved.evidence().id()))).andExpect(status().isNotFound()).andExpect(header().string("Cache-Control", "no-store"));
    var foreign = new Tenant(); foreign.setTenantKey(actor); foreign.setName(actor); foreign = tenants.saveAndFlush(foreign);
    var user = new User(); user.setTenantId(foreign.getId()); user.setUsername(actor + "-foreign"); user.setRole(actor); user.setPassword("unused"); users.saveAndFlush(user);
    authentication(user.getUsername(), foreign.getId());
    mvc.perform(get(contentPath(ticket, saved.evidence().id()))).andExpect(status().isBadRequest());
    mvc.perform(get(contentPath("9223372036854775807", saved.evidence().id()))).andExpect(status().isBadRequest());
  }

  @Test void uploadAuditFailureRollsBackOriginalBytesBudgetAndTicketThenRetrySucceeds() throws Exception {
    String ticket = ticket("evidence-ticket-001");
    jdbc.execute("ALTER TABLE audit_logs ADD CONSTRAINT ck_support_evidence_upload CHECK(action <> 'SUPPORT_TICKET_EVIDENCE_UPLOADED')");
    try {
      assertThatThrownBy(() -> evidence.upload(ticket, form("0"), file(bytes(32)), "evidence-upload-001")).isInstanceOf(RuntimeException.class);
      assertThat(files()).isZero(); assertThat(used()).isZero(); assertThat(service.detail(ticket).ticket().version()).isEqualTo("0");
      assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM support_evidence_budgets WHERE tenant_id=?", Integer.class, tenant)).isZero();
    } finally { dropAuditGuard("ck_support_evidence_upload"); }
    evidence.upload(ticket, form("0"), file(bytes(32)), "evidence-upload-001");
    jdbc.execute("ALTER TABLE audit_logs ADD CONSTRAINT ck_support_evidence_upload CHECK(action <> 'SUPPORT_TICKET_EVIDENCE_UPLOADED' OR detail NOT LIKE '%;version=2')");
    try {
      assertThatThrownBy(() -> evidence.upload(ticket, form("1"), file(bytes(32)), "evidence-upload-002")).isInstanceOf(RuntimeException.class);
      assertThat(files()).isEqualTo(1); assertThat(used()).isEqualTo(32); assertThat(service.detail(ticket).ticket().version()).isEqualTo("1");
      assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM audit_logs WHERE action='SUPPORT_TICKET_EVIDENCE_UPLOADED' AND target=?", Integer.class, ticket)).isEqualTo(1);
    } finally { dropAuditGuard("ck_support_evidence_upload"); }
  }

  @Test void corruptStoredBytesAndFailedDownloadAuditCannotReturnAFile() throws Exception {
    String ticket = ticket("evidence-ticket-001"); byte[] original = bytes(16);
    String id = evidence.upload(ticket, form("0"), file(original), "evidence-upload-001").evidence().id();
    jdbc.update("UPDATE support_ticket_evidence SET content=? WHERE id=?", new byte[]{1}, Long.parseLong(id));
    mvc.perform(get(contentPath(ticket, id))).andExpect(status().isConflict()).andExpect(result -> assertThat(result.getResponse().getContentAsByteArray()).isNotEqualTo(original));
    jdbc.update("UPDATE support_ticket_evidence SET content=?,sha256=? WHERE id=?", original, "0".repeat(64), Long.parseLong(id));
    mvc.perform(get(contentPath(ticket, id))).andExpect(status().isConflict());
    jdbc.update("UPDATE support_ticket_evidence SET sha256=? WHERE id=?", SupportEvidencePolicy.sha256(original), Long.parseLong(id));
    jdbc.execute("ALTER TABLE audit_logs ADD CONSTRAINT ck_support_evidence_download CHECK(action <> 'SUPPORT_TICKET_EVIDENCE_DOWNLOADED')");
    try {
      mvc.perform(get(contentPath(ticket, id))).andExpect(result -> assertThat(result.getResponse().getStatus()).isBetween(400, 599))
          .andExpect(result -> assertThat(result.getResponse().getContentType()).isNotEqualTo(MediaType.APPLICATION_OCTET_STREAM_VALUE));
    } finally { dropAuditGuard("ck_support_evidence_download"); }
    mvc.perform(get(contentPath(ticket, id))).andExpect(status().isOk()).andExpect(content().bytes(original));
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM audit_logs WHERE target=? AND action='SUPPORT_TICKET_EVIDENCE_DOWNLOADED'", Integer.class, ticket)).isEqualTo(1);
    assertThat(used()).isEqualTo(16);
  }

  @Test void simultaneousSameKeyAndVersionCompetitionKeepOneNewFileAndCharge() throws Exception {
    String ticket = ticket("evidence-ticket-001");
    var same = race(() -> evidence.upload(ticket, form("0"), file(bytes(32)), "evidence-race-0001"), () -> evidence.upload(ticket, form("0"), file(bytes(32)), "evidence-race-0001"));
    assertThat(((SupportTicketEvidence.Uploaded) same.get(0)).evidence().id()).isEqualTo(((SupportTicketEvidence.Uploaded) same.get(1)).evidence().id());
    var different = race(() -> outcome(() -> evidence.upload(ticket, form("1"), file(bytes(32)), "evidence-race-0002")),
        () -> outcome(() -> evidence.upload(ticket, form("1"), file(bytes(32)), "evidence-race-0003")));
    assertThat(different.stream().filter(Objects::isNull).count()).isEqualTo(1);
    assertThat(different.stream().filter(OperationConflictException.class::isInstance).count()).as("Concurrent outcomes: %s", different).isEqualTo(1);
    assertThat(files()).isEqualTo(2); assertThat(used()).isEqualTo(64); assertThat(service.detail(ticket).ticket().version()).isEqualTo("2");
  }

  @Test void independentTicketsCompeteOnTheActualTenantStorageBudget() throws Exception {
    String first = ticket("evidence-ticket-001"), second = ticket("evidence-ticket-002"), third = ticket("evidence-ticket-003");
    evidence.upload(first, form("0"), file(bytes(40)), "evidence-upload-001"); evidence.upload(first, form("1"), file(bytes(40)), "evidence-upload-002");
    var outcomes = race(() -> outcome(() -> evidence.upload(second, form("0"), file(bytes(48)), "evidence-race-0001")),
        () -> outcome(() -> evidence.upload(third, form("0"), file(bytes(48)), "evidence-race-0001")));
    assertThat(outcomes.stream().filter(Objects::isNull).count()).isEqualTo(1);
    assertThat(outcomes.stream().filter(value -> value instanceof IllegalStateException && ((Throwable) value).getMessage().contains("租户证据")).count())
        .as("Concurrent outcomes: %s", outcomes).isEqualTo(1);
    assertThat(used()).isEqualTo(128); assertThat(files()).isEqualTo(3);
    assertThat(List.of(service.detail(second).ticket().version(), service.detail(third).ticket().version())).containsExactlyInAnyOrder("0", "1");
  }

  @Test void evidenceAndWorkflowStartShareTheTicketVersionWithoutLockInversionOrOrphans() throws Exception {
    String ticket = ticket("evidence-ticket-001"); grant("workflow:read"); grant("workflow:execute");
    String key = actor + "-review";
    workflows.define(key, 1, Map.of("runtime", "GRAPH", "nodes", List.of(Map.of("key", "start", "type", "START", "next", "review"),
        Map.of("key", "review", "type", "APPROVAL", "next", "end"), Map.of("key", "end", "type", "END"))), actor);
    var outcomes = race(() -> outcome(() -> evidence.upload(ticket, form("0"), file(bytes(32)), "evidence-race-0001")),
        () -> outcome(() -> supportWorkflows.start(ticket, new SupportTicketRequests.Review("0", key, "1", "独立核对"), "workflow-race-0001")));
    assertThat(outcomes.stream().filter(Objects::isNull).count()).isEqualTo(1); assertThat(outcomes.stream().filter(OperationConflictException.class::isInstance).count()).isEqualTo(1);
    int workflows = jdbc.queryForObject("SELECT COUNT(*) FROM support_ticket_workflows WHERE tenant_id=? AND ticket_id=?", Integer.class, tenant, Long.parseLong(ticket));
    assertThat(files() + workflows).isEqualTo(1); assertThat(service.detail(ticket).ticket().version()).isEqualTo("1");
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM workflow_instances WHERE business_type='support-ticket-review' AND business_key=?", Integer.class, ticket)).isEqualTo(workflows);
    assertThat(used()).isEqualTo(files() * 32L);
  }

  @Test void pageAttachmentExpiryDoesNotExpireOrDeleteIndependentTicketEvidence() throws Exception {
    String ticket = ticket("evidence-ticket-001"); var saved = evidence.upload(ticket, form("0"), file(bytes(8)), "evidence-upload-001");
    String old = UUID.randomUUID().toString(); long owner = users.findByUsernameAndTenantId(actor, tenant).orElseThrow().getId();
    jdbc.update("INSERT INTO page_attachments(id,tenant_id,owner_id,game_id,environment_id,zone_id,filename,bytes_count,sha256,expires_at,content) VALUES(?,?,?,0,0,0,'old.txt',3,?,'2020-01-01 00:00:00',?)",
        old, tenant, owner, SupportEvidencePolicy.sha256(new byte[]{1,2,3}), new byte[]{1,2,3});
    pageAttachments.removeExpired();
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM page_attachments WHERE id=?", Integer.class, old)).isZero();
    mvc.perform(get(contentPath(ticket, saved.evidence().id()))).andExpect(status().isOk()).andExpect(content().bytes(bytes(8)));
    assertThat(files()).isEqualTo(1); assertThat(used()).isEqualTo(8);
  }
}
