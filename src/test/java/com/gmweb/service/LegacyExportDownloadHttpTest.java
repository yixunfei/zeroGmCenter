package com.gmweb.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.gmweb.model.*;
import com.gmweb.repo.ExportJobRepository;
import com.gmweb.repo.QueryDefinitionRepository;
import com.gmweb.security.AuthorizationService;
import com.gmweb.security.TenantContext;
import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.autoconfigure.web.servlet.MockMvcPrint;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.SpyBean;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * Real JWT/filter/tenant, real P/Facts/Policy/Subject/C and a controlled ObjectStore for both
 * legacy download entrypoints. The fixture is the committed one used by PREPARE/READ; only the
 * object store is mocked so failure/callback timing stays controllable.
 */
@SpringBootTest(properties = {
    "spring.datasource.url=jdbc:h2:mem:legacy-download-http;MODE=MySQL;DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=10000",
    "spring.datasource.username=sa", "spring.datasource.password=",
    "spring.jpa.hibernate.ddl-auto=none", "app.data-platform.worker.enabled=false",
    "app.scheduler.enabled=false", "app.scheduler.recovery.enabled=false",
    "app.platform.worker.fixed-delay-ms=3600000", "spring.task.scheduling.enabled=false"
})
@AutoConfigureMockMvc(print = MockMvcPrint.NONE)
class LegacyExportDownloadHttpTest extends LegacyDownloadPreparationFixture {
  private static final String PASSWORD = "legacy-http-test-password";
  private static final Instant PAST = Instant.parse("2020-01-01T00:00:00Z");

  @Autowired MockMvc mvc;
  @Autowired ObjectMapper json;
  @Autowired PasswordEncoder encoder;
  @SpyBean AuditService audit;
  @SpyBean ExportJobRepository jobRows;
  @SpyBean QueryDefinitionRepository definitionRows;
  @SpyBean AuthorizationService authorizationSpy;

  private String caller;

  @BeforeEach
  void httpSetup() throws Exception {
    reset(objectStore, metrics, audit, jobRows, definitionRows, authorizationSpy);
    User user = users.findByUsernameAndTenantId("actual-caller", 1L).orElseThrow();
    user.setPassword(encoder.encode(PASSWORD));
    users.saveAndFlush(user);
    jdbc.update("DELETE FROM zone");
    jdbc.update("DELETE FROM game_environments");
    jdbc.update("DELETE FROM games");
    SecurityContextHolder.clearContext();
    TenantContext.clear();
    caller = login("actual-caller");
    clearInvocations(objectStore, metrics, audit, jobRows, definitionRows, authorizationSpy);
  }

  @AfterEach
  void httpClear() {
    reset(objectStore, metrics, audit, jobRows, definitionRows, authorizationSpy);
    SecurityContextHolder.clearContext();
    TenantContext.clear();
  }

  @Test
  void csvIdAndJsonTokenKeepContractAndRecordOneSuccessEach() throws Exception {
    byte[] csv = csvBytes();
    when(objectStore.read(job.getObjectKey())).thenAnswer(call -> {
      assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
      return csv;
    });

    MockHttpServletResponse id = byId(caller, job.getId());
    assertSuccess(id, csv, "text/csv; charset=UTF-8",
        "attachment; filename=\"export-" + job.getId() + ".csv\"");
    assertThat(count()).isEqualTo(8);
    assertThat(downloadsAudited("actual-caller")).isEqualTo(1);
    verify(metrics, times(1)).recordExportDownload();
    verify(metrics, never()).recordExportDownloadRejected(anyString());
    verify(objectStore).read(job.getObjectKey());
    verifyNoMoreInteractions(objectStore);
    // The format is no longer prefetched through a job lookup before the reviewed read.
    verify(jobRows, never()).findByTenantIdAndId(any(), any());

    job = artifact("JSON");
    reset(objectStore, metrics, audit);
    byte[] jsonBytes = jsonBytes();
    when(objectStore.read(job.getObjectKey())).thenReturn(jsonBytes);
    MockHttpServletResponse token = byToken(caller, job.getDownloadToken(), null);
    assertSuccess(token, jsonBytes, "application/json", "attachment; filename=\"export.json\"");
    assertThat(count()).isEqualTo(8);
    assertThat(downloadsAudited("actual-caller")).isEqualTo(1);
    verify(metrics, times(1)).recordExportDownload();
    verify(objectStore).read(job.getObjectKey());
    verifyNoMoreInteractions(objectStore);
  }

  @Test
  void tokenPathKeepsTheObservableUtf8BytesToStringToBytesConversion() throws Exception {
    byte[] raw = new byte[] {(byte) 0xC3, (byte) 0x28, 'a'};
    job = artifact("CSV", raw);
    when(objectStore.read(job.getObjectKey())).thenReturn(raw);
    byte[] converted = new String(raw, StandardCharsets.UTF_8).getBytes(StandardCharsets.UTF_8);
    assertThat(converted).isNotEqualTo(raw);

    MockHttpServletResponse token = byToken(caller, job.getDownloadToken(), null);
    assertSuccess(token, converted, "text/csv; charset=UTF-8", "attachment; filename=\"export.csv\"");
    assertThat(token.getContentAsByteArray()).isNotEqualTo(raw);
    assertThat(count()).isEqualTo(8);
    verify(metrics, times(1)).recordExportDownload();
    verify(objectStore).read(job.getObjectKey());
  }

  @Test
  void unknownAndCrossTenantLocatorsStay400WithoutExistenceLeak() throws Exception {
    ExportJob foreign = new ExportJob();
    foreign.setTenantId(2L);
    foreign.setQueryKey("foreign-secret-query");
    foreign.setRequestedBy("foreign-requester");
    foreign.setFormat("CSV");
    foreign.setStatus(ExportJob.SUCCEEDED);
    foreign.setDownloadToken("foreign-secret-token");
    foreign.setTokenExpiresAt(Instant.parse("2030-01-02T03:04:05Z"));
    foreign = jobs.saveAndFlush(foreign);
    String foreignToken = foreign.getDownloadToken();

    for (MockHttpServletResponse response : List.of(
        byId(caller, 9_999_999L),
        byToken(caller, "unknown-token", null),
        byId(caller, foreign.getId()),
        byToken(caller, foreignToken, null))) {
      JsonNode body = assertFailure(response, 400, "VALIDATION_ERROR");
      assertThat(body.path("message").asText()).isEqualTo("Download not found");
      assertThat(response.getContentAsString()).doesNotContain("foreign-secret-query",
          foreignToken, "foreign-requester");
    }
    verify(metrics, times(4)).recordExportDownloadRejected("VALIDATION_ERROR");
    verify(metrics, never()).recordExportDownload();
    verifyNoInteractions(objectStore, audit);
  }

  @Test
  void missingFactsRejectBothEntriesWithoutObjectReadOrSuccessEffects() throws Exception {
    jdbc.update("UPDATE export_jobs SET artifact_facts_id=NULL WHERE id=?", job.getId());
    jdbc.update("DELETE FROM legacy_export_artifact_facts WHERE export_job_id=?", job.getId());

    assertFailure(byId(caller, job.getId()), 409, "DOWNLOAD_FACTS_REQUIRED");
    assertFailure(byToken(caller, job.getDownloadToken(), null), 409, "DOWNLOAD_FACTS_REQUIRED");
    verify(metrics, times(2)).recordExportDownloadRejected("DOWNLOAD_FACTS_REQUIRED");
    verify(metrics, never()).recordExportDownload();
    verifyNoInteractions(objectStore, audit);
    assertThat(count()).isEqualTo(7);
  }

  @Test
  void unpublishedDefinitionIs403WithoutObjectRead() throws Exception {
    definition.setStatus("DRAFT");
    definitions.saveAndFlush(definition);
    assertDeniedByPolicy("DOWNLOAD_REVALIDATION_DENIED");
  }

  @Test
  void uninterpretableDefinitionIs409() throws Exception {
    definition.setDefinitionJson("{not-json");
    definitions.saveAndFlush(definition);
    assertFailure(byId(caller, job.getId()), 409, "DOWNLOAD_DEFINITION_INVALID");
    verify(metrics, times(1)).recordExportDownloadRejected("DOWNLOAD_DEFINITION_INVALID");
    verify(metrics, never()).recordExportDownload();
    verifyNoInteractions(objectStore, audit);
    assertThat(count()).isEqualTo(7);
  }

  @Test
  void maskedTighteningRequiresRegeneration() throws Exception {
    FieldPolicy policy = new FieldPolicy();
    policy.setTenantId(1L);
    policy.setResourceKind("audit-logs");
    policy.setFieldName("action");
    policy.setMasked(true);
    policy.setMaskPattern("FULL");
    fields.saveAndFlush(policy);

    assertFailure(byId(caller, job.getId()), 409, "DOWNLOAD_REGENERATION_REQUIRED");
    verify(metrics, times(1)).recordExportDownloadRejected("DOWNLOAD_REGENERATION_REQUIRED");
    verify(metrics, never()).recordExportDownload();
    verifyNoInteractions(objectStore, audit);
    assertThat(count()).isEqualTo(7);
  }

  @Test
  void subjectCoverageOwnerAndHeaderRulesUseTheCapturedArtifactScope() throws Exception {
    long otherGame = otherGame();
    assignmentFor(otherGame);

    // Non-requester with a real covering assignment, and a header that must not replace the scope.
    when(objectStore.read(job.getObjectKey())).thenReturn(csvBytes());
    assertSuccess(byId(caller, job.getId(), Long.toString(otherGame)), csvBytes(),
        "text/csv; charset=UTF-8", "attachment; filename=\"export-" + job.getId() + ".csv\"");
    assertThat(count()).isEqualTo(8);
    assertThat(downloadsAudited("actual-caller")).isEqualTo(1);
    verify(objectStore).read(job.getObjectKey());

    // The original requester has no owner exemption: remove the only covering assignment.
    jdbc.update("UPDATE export_jobs SET requested_by=? WHERE id=?", "actual-caller", job.getId());
    assignment.setEnabled(false);
    assignments.saveAndFlush(assignment);
    reset(objectStore, metrics, audit);
    assertFailure(byId(caller, job.getId(), Long.toString(otherGame)), 403,
        "DOWNLOAD_REVALIDATION_DENIED");
    verify(metrics, times(1)).recordExportDownloadRejected("DOWNLOAD_REVALIDATION_DENIED");
    verify(metrics, never()).recordExportDownload();
    verifyNoInteractions(objectStore, audit);
    assertThat(count()).isEqualTo(8);

    // Restoring the real assignment makes the same request pass again.
    assignment.setEnabled(true);
    assignments.saveAndFlush(assignment);
    when(objectStore.read(job.getObjectKey())).thenReturn(csvBytes());
    assertSuccess(byId(caller, job.getId()), csvBytes(), "text/csv; charset=UTF-8",
        "attachment; filename=\"export-" + job.getId() + ".csv\"");
    assertThat(count()).isEqualTo(9);
    assertThat(downloadsAudited("actual-caller")).isEqualTo(2);
  }

  @Test
  void serviceAccountWithoutMemberIsStillDenied() throws Exception {
    String serviceAccount = loginServiceAccount();
    assertFailure(byId(serviceAccount, job.getId()), 403, "DOWNLOAD_REVALIDATION_DENIED");
    verify(metrics, times(1)).recordExportDownloadRejected("DOWNLOAD_REVALIDATION_DENIED");
    verify(metrics, never()).recordExportDownload();
    verifyNoInteractions(objectStore, audit);
    assertThat(count()).isEqualTo(7);
  }

  @Test
  void notReadyAndPrePExpiryAreBoth409InvalidState() throws Exception {
    job.setStatus(ExportJob.RUNNING);
    jobs.saveAndFlush(job);
    assertFailure(byId(caller, job.getId()), 409, "INVALID_STATE");
    verify(metrics, times(1)).recordExportDownloadRejected("INVALID_STATE");
    verify(metrics, never()).recordExportDownload();
    verifyNoInteractions(objectStore, audit);

    job.setStatus(ExportJob.SUCCEEDED);
    job.setTokenExpiresAt(PAST);
    jobs.saveAndFlush(job);
    clearInvocations(metrics);
    assertFailure(byId(caller, job.getId()), 409, "INVALID_STATE");
    assertThat(jobRows.findById(job.getId()).orElseThrow().getStatus())
        .isEqualTo(ExportJob.EXPIRED);
    verify(metrics, times(1)).recordExportDownloadRejected("INVALID_STATE");
    verify(metrics, never()).recordExportDownload();
    verifyNoInteractions(objectStore, audit);
    assertThat(count()).isEqualTo(7);
  }

  @Test
  void cExpiryCommitsOnlyTwoColumnsAndCChangedKeepsTheRow() throws Exception {
    var beforeC = new AtomicReference<Map<String, Object>>();
    when(objectStore.read(job.getObjectKey())).thenAnswer(call -> {
      assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
      jdbc.update("UPDATE export_jobs SET token_expires_at=? WHERE id=?",
          Timestamp.from(PAST), job.getId());
      beforeC.set(row());
      return csvBytes();
    });
    var factsBefore = snapshot("legacy_export_artifact_facts");
    assertFailure(byId(caller, job.getId()), 409, "INVALID_STATE");
    Map<String, Object> after = row();
    assertThat(after.get("STATUS")).isEqualTo("EXPIRED");
    assertThat(after.get("UPDATED_AT")).isNotEqualTo(beforeC.get().get("UPDATED_AT"));
    assertThat(without(after, "STATUS", "UPDATED_AT"))
        .isEqualTo(without(beforeC.get(), "STATUS", "UPDATED_AT"));
    assertThat(snapshot("legacy_export_artifact_facts")).isEqualTo(factsBefore);
    assertThat(count()).isEqualTo(7);
    assertThat(auditCount()).isZero();
    verify(metrics, times(1)).recordExportDownloadRejected("INVALID_STATE");
    verify(metrics, never()).recordExportDownload();

    // A fresh artifact: C detects an object-key change during read and writes nothing.
    job = artifact("CSV");
    reset(objectStore, metrics, audit);
    var changed = new AtomicReference<Map<String, Object>>();
    when(objectStore.read(job.getObjectKey())).thenAnswer(call -> {
      assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
      jdbc.update("UPDATE export_jobs SET object_key='changed-during-read' WHERE id=?", job.getId());
      changed.set(row());
      return csvBytes();
    });
    assertFailure(byId(caller, job.getId()), 409, "INVALID_STATE");
    assertThat(row()).isEqualTo(changed.get());
    assertThat(count()).isEqualTo(7);
    assertThat(auditCount()).isZero();
    verify(metrics, times(1)).recordExportDownloadRejected("INVALID_STATE");
    verify(metrics, never()).recordExportDownload();

    // C's facts re-read can also reject a corrupted row; it must stay a typed 409, not a 500.
    job = artifact("CSV");
    reset(objectStore, metrics, audit);
    when(objectStore.read(job.getObjectKey())).thenAnswer(call -> {
      jdbc.update("UPDATE legacy_export_artifact_facts SET payload_sha256=? WHERE id=?",
          "0".repeat(64), job.getArtifactFactsId());
      return csvBytes();
    });
    assertFailure(byId(caller, job.getId()), 409, "DOWNLOAD_FACTS_INVALID");
    verify(metrics, times(1)).recordExportDownloadRejected("DOWNLOAD_FACTS_INVALID");
    verify(metrics, never()).recordExportDownload();
    assertThat(count()).isEqualTo(7);
    assertThat(auditCount()).isZero();
  }

  @Test
  void digestAndObjectFailuresKeepTheirContracts() throws Exception {
    byte[] source = csvBytes();
    byte[] tampered = source.clone();
    tampered[0] ^= 1;
    when(objectStore.read(job.getObjectKey())).thenReturn(tampered);
    assertFailure(byId(caller, job.getId()), 409, "DOWNLOAD_FACTS_INVALID");
    verify(metrics, times(1)).recordExportDownloadRejected("DOWNLOAD_FACTS_INVALID");
    verify(metrics, never()).recordExportDownload();
    assertThat(count()).isEqualTo(7);
    assertThat(auditCount()).isZero();

    reset(objectStore, metrics);
    when(objectStore.read(job.getObjectKey())).thenThrow(new IllegalArgumentException("Object not found"));
    assertFailure(byId(caller, job.getId()), 400, "VALIDATION_ERROR");
    verify(metrics, times(1)).recordExportDownloadRejected("VALIDATION_ERROR");

    reset(objectStore, metrics);
    when(objectStore.read(job.getObjectKey())).thenThrow(new IllegalStateException("storage unavailable"));
    assertFailure(byId(caller, job.getId()), 409, "INVALID_STATE");
    verify(metrics, times(1)).recordExportDownloadRejected("INTERNAL_ERROR");
    verify(metrics, never()).recordExportDownload();
    assertThat(count()).isEqualTo(7);
    assertThat(auditCount()).isZero();
  }

  @Test
  void auditFailureIs500AndRollsBackTheCountWithoutReturningBytes() throws Exception {
    when(objectStore.read(job.getObjectKey())).thenReturn(csvBytes());
    doThrow(new IllegalStateException("audit failed"))
        .when(audit).record(anyString(), anyString(), anyString(), anyString());
    MockHttpServletResponse response = byId(caller, job.getId());
    assertFailure(response, 500, "INTERNAL_ERROR");
    assertThat(response.getContentAsString()).doesNotContain("action\r\nfixture");
    assertThat(count()).isEqualTo(7);
    assertThat(auditCount()).isZero();
    verify(metrics, times(1)).recordExportDownloadRejected("INTERNAL_ERROR");
    verify(metrics, never()).recordExportDownload();
    verify(objectStore).read(job.getObjectKey());
  }

  @Test
  void definitionAndAuthorizationDatabaseFailuresAre500() throws Exception {
    doThrow(new DataAccessResourceFailureException("db down"))
        .when(definitionRows).findByTenantIdAndQueryKey(1L, definition.getQueryKey());
    assertFailure(byId(caller, job.getId()), 500, "INTERNAL_ERROR");
    verify(metrics, times(1)).recordExportDownloadRejected("INTERNAL_ERROR");
    verify(metrics, never()).recordExportDownload();
    verifyNoInteractions(objectStore, audit);
    assertThat(count()).isEqualTo(7);
    reset(definitionRows);

    clearInvocations(metrics);
    doThrow(new DataAccessResourceFailureException("db down"))
        .when(authorizationSpy).resolveLegacyDownloadPermission(anyLong(), any(), any());
    assertFailure(byId(caller, job.getId()), 500, "INTERNAL_ERROR");
    verify(metrics, times(1)).recordExportDownloadRejected("INTERNAL_ERROR");
    verifyNoInteractions(objectStore, audit);
    assertThat(count()).isEqualTo(7);
  }

  @Test
  void controllerPermissionLayerRejectionsAreNotAdapterRejections() throws Exception {
    assertFailure(byId(null, job.getId()), 401, "AUTH_UNAUTHORIZED");
    verifyNoInteractions(metrics, objectStore, audit);

    String noPermission = loginWithoutPermission();
    assertFailure(byId(noPermission, job.getId()), 403, "FORBIDDEN");
    verifyNoInteractions(metrics, objectStore, audit);
    verify(jobRows, never()).findByTenantIdAndId(any(), any());
  }

  // ---------------------------------------------------------------- helpers

  private void assertDeniedByPolicy(String reason) throws Exception {
    assertFailure(byId(caller, job.getId()), 403, reason);
    verify(metrics, times(1)).recordExportDownloadRejected(reason);
    verify(metrics, never()).recordExportDownload();
    verifyNoInteractions(objectStore, audit);
    assertThat(count()).isEqualTo(7);
  }

  private MockHttpServletResponse byId(String jwt, long id) throws Exception {
    return perform(get("/api/exports/{id}/content", id), jwt, null);
  }

  private MockHttpServletResponse byId(String jwt, long id, String game) throws Exception {
    return perform(get("/api/exports/{id}/content", id), jwt, game);
  }

  private MockHttpServletResponse byToken(String jwt, String token, String game) throws Exception {
    return perform(get("/api/exports/download").param("token", token), jwt, game);
  }

  private static MockHttpServletRequestBuilder get(String path, Object... vars) {
    return MockMvcRequestBuilders.get(path, vars);
  }

  private MockHttpServletResponse perform(
      MockHttpServletRequestBuilder request, String jwt, String game) throws Exception {
    if (jwt != null) request.header("Authorization", "Bearer " + jwt);
    if (game != null) request.header("X-Game", game);
    return mvc.perform(request).andReturn().getResponse();
  }

  private JsonNode assertFailure(MockHttpServletResponse response, int status, String code)
      throws Exception {
    assertThat(response.getStatus()).isEqualTo(status);
    JsonNode body = json.readTree(response.getContentAsString());
    assertThat(body.path("success").asBoolean()).isFalse();
    assertThat(body.path("error").path("code").asText()).isEqualTo(code);
    return body;
  }

  private void assertSuccess(
      MockHttpServletResponse response, byte[] bytes, String contentType, String disposition) {
    assertThat(response.getStatus()).isEqualTo(200);
    assertThat(response.getContentAsByteArray()).isEqualTo(bytes);
    assertThat(response.getContentType()).isEqualTo(contentType);
    assertThat(response.getHeader("Content-Disposition")).isEqualTo(disposition);
  }

  private int count() {
    return jdbc.queryForObject("SELECT download_count FROM export_jobs WHERE id=?", Integer.class,
        job.getId());
  }

  private int auditCount() {
    return jdbc.queryForObject(
        "SELECT COUNT(*) FROM audit_logs WHERE action='EXPORT_DOWNLOADED'", Integer.class);
  }

  private int downloadsAudited(String operator) {
    return jdbc.queryForObject(
        "SELECT COUNT(*) FROM audit_logs WHERE action='EXPORT_DOWNLOADED' AND operator=? AND target=?",
        Integer.class, operator, Long.toString(job.getId()));
  }

  private Map<String, Object> row() {
    return jdbc.queryForMap("SELECT * FROM export_jobs WHERE id=?", job.getId());
  }

  private static Map<String, Object> without(Map<String, Object> row, String... keys) {
    Map<String, Object> copy = new LinkedHashMap<>(row);
    for (String key : keys) copy.remove(key);
    return copy;
  }

  private byte[] csvBytes() {
    return "action\r\nfixture\r\n".getBytes(StandardCharsets.UTF_8);
  }

  private byte[] jsonBytes() {
    return "[{\"action\":\"fixture\"}]".getBytes(StandardCharsets.UTF_8);
  }

  private String login(String username) throws Exception {
    String response = mvc.perform(MockMvcRequestBuilders.post("/api/auth/login")
            .contentType(MediaType.APPLICATION_JSON)
            .content(json.writeValueAsString(Map.of("username", username, "password", PASSWORD))))
        .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isOk())
        .andReturn().getResponse().getContentAsString();
    return json.readTree(response).path("data").path("token").asText();
  }

  private String loginWithoutPermission() throws Exception {
    User user = new User();
    user.setUsername("no-export");
    user.setPassword(encoder.encode(PASSWORD));
    user.setRole("NOEXPORT");
    user.setTenantId(1L);
    user.setEnabled(true);
    users.saveAndFlush(user);
    return login("no-export");
  }

  private String loginServiceAccount() throws Exception {
    Role role = new Role();
    role.setRoleKey("SVC");
    role.setIdentityKey("svc-" + UUID.randomUUID());
    role.setTenantId(null);
    role.setDisplayName("service account");
    role.setEnabled(true);
    role = roles.saveAndFlush(role);
    Permission permission =
        permissions.findByPermissionKeyAndEnabledTrue("export:download").orElseThrow();
    RolePermission grant = new RolePermission();
    grant.setRoleId(role.getId());
    grant.setPermissionId(permission.getId());
    rolePermissions.saveAndFlush(grant);
    User user = new User();
    user.setUsername("service-account");
    user.setPassword(encoder.encode(PASSWORD));
    user.setRole(role.getRoleKey());
    user.setTenantId(1L);
    user.setEnabled(true);
    users.saveAndFlush(user);
    return login("service-account");
  }

  private long otherGame() {
    long id;
    do {
      String key = "http-game-" + UUID.randomUUID().toString().substring(0, 8);
      jdbc.update("INSERT INTO games(tenant_id,game_key,name,platforms,status,enabled)"
          + " VALUES(1,?,?,'PC','ACTIVE',TRUE)", key, key);
      id = jdbc.queryForObject("SELECT id FROM games WHERE tenant_id=1 AND game_key=?", Long.class,
          key);
    } while (id == 11L);
    return id;
  }

  private MemberRoleAssignment assignmentFor(long gameId) {
    ResourceScope scope = new ResourceScope();
    scope.setTenantId(1L);
    scope.setScopeType("GAME");
    scope.setScopeKey(Long.toString(gameId));
    scope = scopes.saveAndFlush(scope);
    MemberRoleAssignment extra = new MemberRoleAssignment();
    extra.setTenantMemberId(assignment.getTenantMemberId());
    extra.setRoleId(assignment.getRoleId());
    extra.setScopeId(scope.getId());
    return assignments.saveAndFlush(extra);
  }
}
