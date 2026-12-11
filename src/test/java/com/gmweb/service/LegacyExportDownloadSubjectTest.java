package com.gmweb.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.*;

import com.gmweb.model.*;
import com.gmweb.platform.ObjectStore;
import com.gmweb.repo.*;
import com.gmweb.security.AuthorizationService;
import com.gmweb.security.TenantContext;
import com.gmweb.service.LegacyExportArtifactFacts.ArtifactScope;
import com.gmweb.service.LegacyExportDownloadFactsService.JobBinding;
import com.gmweb.service.LegacyExportDownloadFactsService.VerifiedFacts;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/** Committed H2 relations and real factory/codec/reader; no mocked authorization decisions. */
@SpringBootTest(properties = {
    "spring.datasource.url=jdbc:h2:mem:legacy-download-subject;MODE=MySQL;DB_CLOSE_DELAY=-1",
    "spring.datasource.username=sa", "spring.datasource.password=",
    "spring.jpa.hibernate.ddl-auto=none", "app.data-platform.worker.enabled=false",
    "app.scheduler.enabled=false", "app.scheduler.recovery.enabled=false",
    "app.platform.worker.fixed-delay-ms=3600000", "spring.task.scheduling.enabled=false"
})
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class LegacyExportDownloadSubjectTest {
  @Autowired LegacyExportDownloadSubjectService subject;
  @Autowired AuthorizationService authorization;
  @Autowired LegacyExportDownloadFactsService reader;
  @Autowired LegacyExportArtifactFactory factory;
  @Autowired LegacyExportArtifactFactRepository factRows;
  @Autowired ExportJobRepository jobs;
  @Autowired UserRepository users;
  @Autowired TenantMemberRepository members;
  @Autowired MemberRoleAssignmentRepository assignments;
  @Autowired RoleRepository roles;
  @Autowired RolePermissionRepository rolePermissions;
  @Autowired PermissionRepository permissions;
  @Autowired ResourceScopeRepository scopes;
  @Autowired JdbcTemplate jdbc;
  @MockBean ObjectStore objectStore;
  @MockBean MetricsService metrics;
  @MockBean CommandWorker commandWorker;
  @MockBean UnifiedTaskWorker unifiedTaskWorker;
  @MockBean MailScheduler mailScheduler;
  @MockBean OutboxWorker outboxWorker;

  private User caller;
  private TenantMember member;
  private Role downloadRole;
  private Permission download;
  private VerifiedFacts verified;

  @BeforeEach
  void seed() {
    assignments.deleteAllInBatch();
    rolePermissions.deleteAllInBatch();
    members.deleteAllInBatch();
    users.deleteAllInBatch();
    permissions.deleteAllInBatch();
    scopes.deleteAllInBatch();
    roles.deleteAllInBatch();
    jdbc.update("DELETE FROM legacy_export_artifact_facts");
    jdbc.update("DELETE FROM export_jobs");
    jdbc.update("DELETE FROM audit_logs");
    jdbc.update("MERGE INTO tenants (id,tenant_key,name,status) KEY(id) VALUES (2,'subject-other','subject-other','ACTIVE')");
    TenantContext.clear();
    TenantContext.set(1L);
    TenantContext.setActor("owner");
    caller = new User();
    caller.setUsername("current-caller");
    caller.setPassword("fixture");
    caller.setRole("ADMIN");
    caller = users.saveAndFlush(caller);
    member = new TenantMember();
    member.setTenantId(1L);
    member.setUserId(caller.getId());
    member = members.saveAndFlush(member);
    download = permission("export:download");
    downloadRole = role("DOWNLOAD", 1L, download);
    authenticate(caller.getUsername(), 1L);
    verified = captured(1L, new ArtifactScope(new LegacyArtifactScope(11L, 22L, 33L), 11L, 22L, 11L));
  }

  @AfterEach
  void clearContext() {
    SecurityContextHolder.clearContext();
    TenantContext.clear();
  }

  @Test
  void a4_2And4PermissionUnionCannotBorrowAnotherAssignmentsCoverage() {
    Role request = role("REQUEST", 1L, permission("export:request"));
    assign(request, scope(1L, "TENANT", "*"));
    ResourceScope game = scope(1L, "GAME", "99");
    assign(downloadRole, game);
    assertThat(authorization.has(authentication(), "export:download")).isTrue();
    check(false);
    game.setScopeKey("11");
    scopes.saveAndFlush(game);
    check(true);
  }

  @Test
  void a4_1TenantDownloadSurvivesDeletionOfAnUnrelatedGameAssignment() {
    assign(downloadRole, scope(1L, "TENANT", "*"));
    var extra = assign(downloadRole, scope(1L, "GAME", "11"));
    check(true);
    assignments.deleteById(extra.getId());
    check(true);
  }

  @Test
  void a4_3CommittedAssignmentRevocationAndRestorationAreVisibleToNewCalls() {
    assign(role("REQUEST", 1L, permission("export:request")), scope(1L, "TENANT", "*"));
    var game = scope(1L, "GAME", "11");
    var assignment = assign(downloadRole, game);
    check(true);
    assignment.setEnabled(false);
    assignments.saveAndFlush(assignment);
    check(false);
    assignment.setEnabled(true);
    assignments.saveAndFlush(assignment);
    check(true);
    assignments.deleteById(assignment.getId());
    check(false);
    assign(downloadRole, game);
    check(true);
  }

  @ParameterizedTest
  @ValueSource(strings = {"TENANT", "GAME", "ENVIRONMENT", "ZONE"})
  void sameTenantNonOwnerCanUseEachCoveringAssignment(String type) {
    String key = switch (type) {
      case "TENANT" -> "*";
      case "GAME" -> "11";
      case "ENVIRONMENT" -> "22";
      default -> "33";
    };
    assign(downloadRole, scope(1L, type, key));
    assertThat(caller.getUsername()).isNotEqualTo("owner");
    check(true);
  }

  @Test
  void tenantWildcardCoversAllNullFactsButGameDoesNotInferParents() {
    var grant = assign(downloadRole, scope(1L, "TENANT", "*"));
    verified = captured(1L, new ArtifactScope(new LegacyArtifactScope(null, null, null), null, null, null));
    check(true);
    assignments.deleteById(grant.getId());
    assign(downloadRole, scope(1L, "GAME", "11"));
    check(false);
    verified = captured(1L, new ArtifactScope(new LegacyArtifactScope(null, 22L, 33L), 11L, 22L, 11L));
    check(false);
  }

  @Test
  void globalEnabledRoleIsValidWithAnActualAssignment() {
    assign(role("GLOBAL_DOWNLOAD", null, download), scope(1L, "TENANT", "*"));
    check(true);
  }

  @ParameterizedTest
  @ValueSource(strings = {"owner", "service-account"})
  void requesterAndServiceAccountHaveNoExemption(String name) {
    caller.setUsername(name);
    caller = users.saveAndFlush(caller);
    authenticate(name, 1L);
    TenantContext.setActor("current-caller");
    assign(downloadRole, scope(1L, "GAME", "99"));
    check(false);
  }

  @ParameterizedTest
  @ValueSource(strings = {"user", "member", "role", "scope", "permission"})
  void committedDisableAndRestoreAreReRead(String relation) {
    ResourceScope scope = scope(1L, "TENANT", "*");
    assign(downloadRole, scope);
    check(true);
    enabled(relation, scope, false);
    check(false);
    enabled(relation, scope, true);
    check(true);
  }

  private void enabled(String relation, ResourceScope scope, boolean enabled) {
    switch (relation) {
      case "user" -> { caller.setEnabled(enabled); users.saveAndFlush(caller); }
      case "member" -> { member.setEnabled(enabled); members.saveAndFlush(member); }
      case "role" -> { downloadRole.setEnabled(enabled); roles.saveAndFlush(downloadRole); }
      case "scope" -> { scope.setEnabled(enabled); scopes.saveAndFlush(scope); }
      case "permission" -> { download.setEnabled(enabled); permissions.saveAndFlush(download); }
      default -> throw new IllegalArgumentException(relation);
    }
  }

  @ParameterizedTest
  @ValueSource(strings = {"user", "member", "role", "scope", "permission"})
  void committedDeletionFailsClosed(String relation) {
    var scope = scope(1L, "TENANT", "*");
    assign(downloadRole, scope);
    check(true);
    switch (relation) {
      case "user" -> users.deleteById(caller.getId());
      case "member" -> members.deleteById(member.getId());
      case "role" -> roles.deleteById(downloadRole.getId());
      case "scope" -> scopes.deleteById(scope.getId());
      case "permission" -> permissions.deleteById(download.getId());
      default -> throw new IllegalArgumentException(relation);
    }
    check(false);
  }

  @Test
  void unlinkingRolePermissionRevokesAndRestoringItRecovers() {
    assign(downloadRole, scope(1L, "TENANT", "*"));
    check(true);
    rolePermissions.deleteAllInBatch(rolePermissions.findByRoleId(downloadRole.getId()));
    check(false);
    grant(downloadRole, download);
    check(true);
  }

  @Test
  void enabledMemberWithoutAssignmentsAndLegacyAdminFallbackCannotGrantCoverage() {
    role("ADMIN", null, download);
    check(false);
    member.setEnabled(false);
    members.saveAndFlush(member);
    assertThat(authorization.has(authentication(), "export:download")).isTrue();
    check(false);
    members.deleteById(member.getId());
    assertThat(authorization.has(authentication(), "export:download")).isTrue();
    check(false);
  }

  @Test
  void crossTenantRoleAndScopeCannotGrantCoverage() {
    var foreign = assign(role("FOREIGN", 2L, download), scope(1L, "TENANT", "*"));
    check(false);
    assignments.deleteById(foreign.getId());
    assign(downloadRole, scope(2L, "TENANT", "*"));
    check(false);
  }

  @Test
  void artifactScopeOverridesRequestContextInBothDirections() {
    var scope = scope(1L, "GAME", "11");
    assign(downloadRole, scope);
    TenantContext.setGame(99L);
    TenantContext.setEnvironment(98L);
    TenantContext.setZone(97L);
    check(true);
    scope.setScopeKey("99");
    scopes.saveAndFlush(scope);
    check(false);
  }

  @Test
  void anonymousMissingUnauthenticatedAndUnknownUsersAreDenied() {
    assign(downloadRole, scope(1L, "TENANT", "*"));
    check(true);
    SecurityContextHolder.clearContext();
    check(false);
    SecurityContextHolder.getContext().setAuthentication(
        new UsernamePasswordAuthenticationToken(caller.getUsername(), null));
    check(false);
    var anonymous = new AnonymousAuthenticationToken("fixture", caller.getUsername(),
        List.of(new SimpleGrantedAuthority("ROLE_ADMIN")));
    anonymous.setDetails(1L);
    SecurityContextHolder.getContext().setAuthentication(anonymous);
    check(false);
    authenticate("missing-user", 1L);
    check(false);
  }

  @Test
  void tenantFactsAndAuthenticationMustAgreeWithoutChangingContext() {
    assign(downloadRole, scope(1L, "TENANT", "*"));
    check(true);
    assertReadOnly(() -> denied(() -> subject.review(2L, verified)));
    assertReadOnly(() -> denied(() -> subject.review(0L, verified)));
    assertReadOnly(() -> denied(() -> subject.review(1L, null)));
    authenticate(caller.getUsername(), 2L);
    check(false);
    authenticate(caller.getUsername(), null);
    check(true);
    TenantContext.set(2L);
    check(false);
    TenantContext.clear();
    check(false);
    TenantContext.set(1L);
    authenticate(caller.getUsername(), 1L);
    verified = captured(2L, verified.facts().scope());
    check(false);
  }

  @Test
  void repositoryInfrastructureFailureEscapesAsTheSameInstance() {
    UserRepository failing = mock(UserRepository.class);
    var failure = new DataAccessResourceFailureException("fixture infrastructure failure");
    when(failing.findByUsernameAndTenantId(caller.getUsername(), 1L)).thenThrow(failure);
    var failingAuthorization = new AuthorizationService(failing, members, assignments, roles,
        rolePermissions, permissions, scopes);
    var service = new LegacyExportDownloadSubjectService(failingAuthorization);
    assertReadOnly(() -> assertThatThrownBy(() -> service.review(1L, verified)).isSameAs(failure));
  }

  private Permission permission(String key) {
    Permission row = new Permission();
    row.setPermissionKey(key);
    row.setResource("export");
    row.setAction(key.substring(key.indexOf(':') + 1));
    return permissions.saveAndFlush(row);
  }

  private Role role(String key, Long tenant, Permission permission) {
    Role row = new Role();
    row.setRoleKey(key);
    row.setIdentityKey(key + "-" + tenant);
    row.setDisplayName(key);
    row.setTenantId(tenant);
    row = roles.saveAndFlush(row);
    grant(row, permission);
    return row;
  }

  private void grant(Role role, Permission permission) {
    RolePermission row = new RolePermission();
    row.setRoleId(role.getId());
    row.setPermissionId(permission.getId());
    rolePermissions.saveAndFlush(row);
  }

  private ResourceScope scope(long tenant, String type, String key) {
    ResourceScope row = new ResourceScope();
    row.setTenantId(tenant);
    row.setScopeType(type);
    row.setScopeKey(key);
    row.setScopeValue("not-an-authorization-input");
    return scopes.saveAndFlush(row);
  }

  private MemberRoleAssignment assign(Role role, ResourceScope scope) {
    MemberRoleAssignment row = new MemberRoleAssignment();
    row.setTenantMemberId(member.getId());
    row.setRoleId(role.getId());
    row.setScopeId(scope.getId());
    return assignments.saveAndFlush(row);
  }

  private void authenticate(String name, Long tenant) {
    var auth = new UsernamePasswordAuthenticationToken(name, null, List.of());
    auth.setDetails(tenant);
    SecurityContextHolder.getContext().setAuthentication(auth);
  }

  private org.springframework.security.core.Authentication authentication() {
    return SecurityContextHolder.getContext().getAuthentication();
  }

  private VerifiedFacts captured(long tenant, ArtifactScope scope) {
    QueryDefinition definition = new QueryDefinition();
    definition.setId(1L);
    definition.setTenantId(tenant);
    definition.setQueryKey("subject-fixture");
    definition.setSourceKind("JPA");
    definition.setSourceRef("audit-logs");
    definition.setDefinitionJson("{}");
    ExportJob job = new ExportJob();
    job.setTenantId(tenant);
    job.setQueryKey(definition.getQueryKey());
    job.setRequestedBy("owner");
    job.setFormat("CSV");
    job.setStatus(ExportJob.RUNNING);
    job = jobs.saveAndFlush(job);
    var rule = new ExportColumnRule("action", ExportColumnRule.CLEAR, null, ExportColumnRule.PRESENT);
    var draft = factory.capture(job, ResolvedDefinition.of(definition),
        ExportProjectionPlan.of(1, List.of(rule)), List.of("action"), Map.of(), Map.of(),
        scope, "subject/" + job.getId(), "fixture-mark",
        "action\r\nfixture\r\n".getBytes(StandardCharsets.UTF_8), 1);
    var facts = draft.factsAt(Instant.parse("2026-10-29T00:00:00Z"));
    var payload = LegacyExportArtifactFactsCodec.encode(facts);
    var row = new LegacyExportArtifactFact();
    row.setTenantId(tenant);
    row.setExportJobId(job.getId());
    row.setSchemaVersion(facts.schemaVersion());
    row.setGeneratedAt(facts.generation().generatedAt());
    row.setPayloadJson(new String(payload.copyPayload(), StandardCharsets.UTF_8));
    row.setPayloadSha256(payload.sha256());
    row = factRows.saveAndFlush(row);
    job.setArtifactFactsId(row.getId());
    job.setStatus(ExportJob.SUCCEEDED);
    job.setObjectKey(facts.identity().objectKey());
    job.setWatermark(facts.identity().watermark());
    job.setDownloadCount(7);
    job = jobs.saveAndFlush(job);
    return reader.read(tenant, JobBinding.from(job));
  }

  private void check(boolean allowed) {
    assertReadOnly(() -> {
      if (allowed) subject.review(1L, verified);
      else denied(() -> subject.review(1L, verified));
    });
  }

  private void denied(Runnable call) {
    assertThatThrownBy(call::run).isExactlyInstanceOf(LegacyExportDownloadPolicyException.class)
        .hasMessage("DOWNLOAD_REVALIDATION_DENIED")
        .satisfies(error -> assertThat(((LegacyExportDownloadPolicyException) error).reason())
            .isEqualTo(LegacyExportDownloadPolicyException.Reason.DOWNLOAD_REVALIDATION_DENIED));
  }

  private void assertReadOnly(Runnable call) {
    var jobsBefore = snapshot("export_jobs");
    var factsBefore = snapshot("legacy_export_artifact_facts");
    var auditsBefore = snapshot("audit_logs");
    var context = TenantContext.snapshot();
    var auth = authentication();
    clearInvocations(objectStore, metrics);
    call.run();
    verifyNoInteractions(objectStore, metrics);
    assertThat(snapshot("export_jobs")).isEqualTo(jobsBefore);
    assertThat(snapshot("legacy_export_artifact_facts")).isEqualTo(factsBefore);
    assertThat(snapshot("audit_logs")).isEqualTo(auditsBefore);
    assertThat(TenantContext.snapshot()).isEqualTo(context);
    assertThat(authentication()).isSameAs(auth);
  }

  /** Compare every persisted column by value, including CLOB payloads and download_count=7. */
  private List<Map<String, String>> snapshot(String table) {
    return jdbc.query("SELECT * FROM " + table + " ORDER BY id", (rs, index) -> {
      Map<String, String> values = new java.util.LinkedHashMap<>();
      for (int column = 1; column <= rs.getMetaData().getColumnCount(); column++) {
        values.put(rs.getMetaData().getColumnLabel(column), rs.getString(column));
      }
      return values;
    });
  }
}
