package com.gmweb.repo;

import static com.gmweb.service.LegacyApprovalHint.Kind.*;
import static com.gmweb.service.LegacyApprovalHint.Outcome.*;
import static com.gmweb.service.LegacyApprovalRecipients.Group.*;
import static com.gmweb.service.LegacyApprovalRecipients.Status.*;
import static org.assertj.core.api.Assertions.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.gmweb.model.Role;
import com.gmweb.security.TenantContext;
import com.gmweb.service.*;
import com.gmweb.service.LegacyApprovalEvent.Entry;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.*;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

class LegacyApprovalRecipientsH2Test {
  static LegacyApprovalRecipientsFixture f;
  @BeforeAll static void open() throws Exception { f = new LegacyApprovalRecipientsFixture(false); }
  @AfterAll static void close() { if (f != null) f.close(); }
  @BeforeEach void reset() {
    f.reset(); TenantContext.set(88L); TenantContext.setGame(11L); TenantContext.setEnvironment(12L);
    TenantContext.setZone(13L); TenantContext.setTrace("caller-trace"); TenantContext.setActor("caller-actor");
    var auth = new UsernamePasswordAuthenticationToken("stale-caller", null,
        List.of(new SimpleGrantedAuthority("export:approve")));
    auth.setDetails(88L); SecurityContextHolder.getContext().setAuthentication(auth);
  }
  @AfterEach void clear() { TenantContext.clear(); SecurityContextHolder.clearContext(); }

  @Test void sixEventGroupsAndEntryPrecedenceAreDerivedFromCurrentPermissions() {
    var pending = check(f, observePending(f));
    assertThat(ids(pending)).containsExactlyInAnyOrder(f.owner, f.approver);
    assertReference(pending, f.owner, Set.of(REQUESTER, APPROVER), Entry.ITEM);
    assertReference(pending, f.approver, Set.of(APPROVER), Entry.ITEM);
    assertThat(f.observedPrincipals).contains("owner", "approver").doesNotContain("stale-caller");
    assertThat(f.business.freshReadOnly).isTrue();
    var recovery = check(f, f.business.observer.observe(new LegacyApprovalPendingObservation(41, 30, 10, 20)));
    assertThat(ids(recovery)).containsExactlyInAnyOrder(f.owner, f.approver);
    assertThat(recovery.observation().committedOutcome()).isNull();

    f.business.childState("RUNNING", "APPROVED");
    var decided = check(f, f.business.observer.observe(f.business.child(APPROVAL_DECIDED, APPROVED)));
    assertThat(ids(decided)).containsExactlyInAnyOrder(f.owner, f.operations);
    assertReference(decided, f.owner, Set.of(REQUESTER, OPERATIONS), Entry.ITEM);
    assertReference(decided, f.operations, Set.of(OPERATIONS), Entry.RUN_APPROVAL);
    f.business.childState("REJECTED", "EXPIRED");
    var expired = check(f, f.business.observer.observe(f.business.child(APPROVAL_EXPIRED, EXPIRED)));
    assertThat(ids(expired)).containsExactlyInAnyOrder(f.owner, f.operations);
    assertReference(expired, f.owner, Set.of(REQUESTER, OPERATIONS), Entry.ITEM);

    f.business.parentState("UNKNOWN"); f.business.childState("PENDING_APPROVAL", "PENDING");
    int detailReads = f.reads.details;
    var unknown = check(f, f.business.observer.observe(f.business.parent(PARENT_UNKNOWN, UNKNOWN, 20L)));
    assertThat(ids(unknown)).containsExactlyInAnyOrder(f.owner, f.operations);
    assertReference(unknown, f.owner, Set.of(OPERATIONS), Entry.RUN_APPROVAL);
    f.business.childState("SUCCEEDED", "APPROVED");
    var late = check(f, f.business.observer.observe(f.business.child(LATE_CHILD_TERMINAL, FAILED)));
    assertThat(f.reads.details).isEqualTo(detailReads);
    assertThat(ids(late)).containsExactlyInAnyOrder(f.owner, f.operations);
    assertThat(late.observation().committedOutcome()).isEqualTo(FAILED);
    assertThat(late.observation().childStatus()).isEqualTo(LegacyApprovalEvent.Child.SUCCEEDED);
    f.business.parentState("SUCCEEDED");
    var manual = check(f, f.business.observer.observe(f.business.parent(MANUAL_RESOLVED, SUCCEEDED, 20L)));
    assertThat(ids(manual)).containsExactlyInAnyOrder(f.owner, f.operations);
    assertReference(manual, f.owner, Set.of(REQUESTER, OPERATIONS), Entry.ITEM);
    assertThat(manual.revision()).isNotBlank(); assertThat(manual.contentVersion()).isNotBlank();
    assertThatThrownBy(() -> manual.references().clear()).isInstanceOf(UnsupportedOperationException.class);
    assertThatThrownBy(() -> manual.references().get(0).groups().clear()).isInstanceOf(UnsupportedOperationException.class);
    assertThat(manual.toString()).doesNotContain("internal-");
    assertThat(manual.references().get(0).toString()).doesNotContain("internal-");
    assertThatCode(() -> assertThat(new ObjectMapper().findAndRegisterModules().writeValueAsString(manual))
        .doesNotContain("internal-", "requestedBy", "password", "token")).doesNotThrowAnyException();
  }

  @Test void ownerMustMatchPreciselyAndOtherTenantSameNameCannotBorrowIdentity() {
    f.business.childState("REJECTED", "EXPIRED");
    var observed = f.business.observer.observe(f.business.child(APPROVAL_EXPIRED, EXPIRED));
    f.business.jdbc.update("UPDATE export_jobs SET requested_by='other' WHERE id=20");
    var result = check(f, observed);
    assertReference(result, f.other, Set.of(REQUESTER), Entry.ITEM);
    assertReference(result, f.owner, Set.of(OPERATIONS), Entry.RUN_APPROVAL);
    f.business.jdbc.update("UPDATE export_jobs SET requested_by='Owner' WHERE id=20");
    var caseMismatch = check(f, observed);
    assertThat(ids(caseMismatch)).doesNotContain(f.other);
    assertReference(caseMismatch, f.owner, Set.of(OPERATIONS), Entry.RUN_APPROVAL);
    f.configure(f.foreign);
    assertThat(check(f, observed).status()).isEqualTo(NO_RECIPIENT);
  }

  @Test void disabledLockedTenantAndAllPermissionRelationsAreRechecked() {
    var observed = observePending(f);
    f.configure(f.approver);
    assertThat(ids(check(f, observed))).containsExactly(f.approver);
    for (String change : List.of("users", "tenant_members", "member_role_assignments", "roles", "resource_scopes", "permissions")) {
      String where = switch (change) {
        case "users" -> "id=" + f.approver;
        case "tenant_members" -> "id=" + f.approverMember;
        case "member_role_assignments" -> "tenant_member_id=" + f.approverMember;
        case "roles" -> "id=" + f.approverRole;
        case "resource_scopes" -> "id=" + f.scope;
        default -> "id=" + f.approvePermission;
      };
      f.business.jdbc.update("UPDATE " + change + " SET enabled=FALSE WHERE " + where);
      assertThat(check(f, observed).status()).as(change).isEqualTo(NO_RECIPIENT);
      f.business.jdbc.update("UPDATE " + change + " SET enabled=TRUE WHERE " + where);
      assertThat(ids(check(f, observed))).as(change).containsExactly(f.approver);
    }
    f.business.jdbc.update("UPDATE users SET locked_until=? WHERE id=?", java.sql.Timestamp.valueOf(java.time.LocalDateTime.now().plusDays(1)), f.approver);
    assertThat(check(f, observed).status()).isEqualTo(NO_RECIPIENT);
    f.business.jdbc.update("UPDATE users SET locked_until=NULL WHERE id=?", f.approver);
    f.business.jdbc.update("UPDATE tenants SET lifecycle_state='SUSPENDED' WHERE id=41");
    assertThat(check(f, observed).status()).isEqualTo(NO_RECIPIENT);
    f.business.jdbc.update("UPDATE tenants SET lifecycle_state='READ_ONLY' WHERE id=41");
    assertThat(ids(check(f, observed))).containsExactly(f.approver);
  }

  @Test void legacyGlobalRoleFallbackNeedsAnActualEnabledPermission() {
    long[] legacy = new long[2];
    new TransactionTemplate(f.tx).executeWithoutResult(s -> {
      f.role("LEGACY_APPROVER", null, f.approvePermission);
      legacy[0] = f.user("legacy", 41, "LEGACY_APPROVER");
      f.role("LEGACY_EMPTY", null);
      legacy[1] = f.user("legacy-empty", 41, "LEGACY_EMPTY");
    });
    f.configure(legacy);
    assertThat(ids(check(f, observePending(f)))).containsExactly(legacy[0]);
    f.business.jdbc.update("UPDATE permissions SET enabled=FALSE WHERE id=?", f.approvePermission);
    assertThat(check(f, observePending(f)).status()).isEqualTo(NO_RECIPIENT);
  }

  @Test void lostChangedAmbiguousAndInvalidAnchorsCloseAndStalePendingIsSkipped() {
    var original = observePending(f);
    var o = original.observation();
    var forged = new LegacyApprovalObservation(o.tenantId(), 999, o.runId(), o.exportId(), o.eventKind(),
        o.committedOutcome(), o.source(), o.parentStatus(), o.childStatus(), o.approvalState(),
        o.observedAt(), o.manualRequired(), o.entry());
    assertThat(check(f, new LegacyApprovalObservationResult(forged, original.definitionContext(), null)).status())
        .isEqualTo(ANCHOR_INVALID);
    f.business.childState("RUNNING", "APPROVED");
    assertThat(check(f, original).status()).isEqualTo(PRECONDITION_NOT_MET);
    f.business.childState("PENDING_APPROVAL", "PENDING");
    f.business.jdbc.update("UPDATE scheduled_jobs SET task_type='QUERY' WHERE id=10");
    assertThat(check(f, original).status()).isEqualTo(ANCHOR_INVALID);
    f.business.jdbc.update("UPDATE scheduled_jobs SET task_type='EXPORT',game_id=999 WHERE id=10");
    assertThat(check(f, original).status()).isEqualTo(ANCHOR_INVALID);
    f.business.jdbc.update("UPDATE scheduled_jobs SET game_id=71 WHERE id=10");
    f.business.jdbc.update("INSERT INTO scheduled_job_runs VALUES(31,41,10,'SUBMITTED','EXPORT',20,NULL,0,0)");
    assertThat(check(f, original).status()).isEqualTo(ANCHOR_INVALID);
    f.business.jdbc.update("DELETE FROM scheduled_job_runs WHERE id=31");
    f.business.jdbc.update("UPDATE scheduled_job_runs SET related_entity_id=21 WHERE id=30");
    assertThat(check(f, original).status()).isEqualTo(ANCHOR_INVALID);
    f.business.jdbc.update("UPDATE scheduled_job_runs SET related_entity_id=20 WHERE id=30");
    f.business.childState("PENDING_APPROVAL", "APPROVED");
    assertThat(check(f, original).status()).isEqualTo(ANCHOR_INVALID);
    f.business.childState("PENDING_APPROVAL", "PENDING");
    f.business.jdbc.update("UPDATE export_jobs SET tenant_id=42 WHERE id=20");
    assertThat(check(f, original).status()).isEqualTo(ANCHOR_INVALID);
  }

  @Test void unknownWithoutChildUsesOnlyOperationsHistory() {
    f.business.jdbc.update("UPDATE scheduled_job_runs SET status='UNKNOWN',related_entity_type=NULL,related_entity_id=NULL WHERE id=30");
    var observed = f.business.observer.observe(f.business.parent(PARENT_UNKNOWN, UNKNOWN, null));
    int detailReads = f.reads.details;
    var result = check(f, observed);
    assertThat(f.reads.details).isEqualTo(detailReads);
    assertThat(ids(result)).containsExactlyInAnyOrder(f.owner, f.operations);
    assertReference(result, f.owner, Set.of(OPERATIONS), Entry.HISTORY);
    assertThat(result.observation().readEntry(Entry.HISTORY)).endsWith("/runs");
  }

  @Test void routeClosuresAndInfrastructureFailureAreDistinctAndRestoreContext() {
    var observed = observePending(f);
    load("legacyApprovalEvents: {enabled: false}");
    assertThat(check(f, observed).status()).isEqualTo(DISABLED);
    load("legacyApprovalEvents: {enabled: true}");
    assertThat(check(f, observed).status()).isEqualTo(NO_ROUTE);
    load("legacyApprovalEvents: [invalid]");
    assertThat(check(f, observed).status()).isEqualTo(ROUTE_INVALID);
    f.configure();
    assertThat(check(f, observed).status()).isEqualTo(NO_ROUTE);
    f.configure(f.other);
    assertThat(check(f, observed).status()).isEqualTo(NO_RECIPIENT);
    f.business.fail.set(true);
    assertThat(check(f, observed).status()).isEqualTo(PREPARE_FAILED);
    f.business.fail.set(false);
  }

  @Test void committedRevocationBeatsOldTransactionEntityAndAuthentication() throws Exception {
    realRevocation(f);
  }

  static void realRevocation(LegacyApprovalRecipientsFixture f) throws Exception {
    realRevocation(f, observed -> check(f, observed));
  }

  static void realRevocation(LegacyApprovalRecipientsFixture f,
      java.util.function.Function<LegacyApprovalObservationResult, LegacyApprovalRecipients> resolve) throws Exception {
    var original = observePending(f);
    f.configure(f.approver);
    assertThat(ids(resolve.apply(original))).containsExactly(f.approver);
    var pool = Executors.newSingleThreadExecutor();
    var outer = new TransactionTemplate(f.tx); outer.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
    try {
      outer.executeWithoutResult(status -> {
        Role cached = f.em.find(Role.class, f.approverRole);
        assertThat(cached.isEnabled()).isTrue();
        assertThat(f.business.jdbc.queryForObject("SELECT COUNT(*) FROM role_permissions WHERE role_id=?", Integer.class, f.approverRole)).isEqualTo(1);
        try { assertThat(pool.submit(() -> f.business.jdbc.update("DELETE FROM role_permissions WHERE role_id=?", f.approverRole)).get(10, TimeUnit.SECONDS)).isEqualTo(1); }
        catch (Exception e) { throw new AssertionError(e); }
        assertThat(f.em.find(Role.class, f.approverRole)).isSameAs(cached);
        assertThat(f.business.jdbc.queryForObject("SELECT COUNT(*) FROM role_permissions WHERE role_id=?", Integer.class, f.approverRole)).isEqualTo(1);
        assertThat(resolve.apply(original).status()).isEqualTo(NO_RECIPIENT);
      });
      f.business.jdbc.update("INSERT INTO role_permissions(role_id,permission_id) VALUES(?,?)", f.approverRole, f.approvePermission);
      assertThat(ids(resolve.apply(original))).containsExactly(f.approver);
    } finally { pool.shutdownNow(); assertThat(pool.awaitTermination(10, TimeUnit.SECONDS)).isTrue(); }
  }

  static LegacyApprovalObservationResult observePending(LegacyApprovalRecipientsFixture f) {
    return f.business.observer.observe(f.business.parent(APPROVAL_PENDING, SUBMITTED, 20L));
  }
  static LegacyApprovalRecipients check(LegacyApprovalRecipientsFixture f, LegacyApprovalObservationResult o) {
    var state = f.business.snapshot(); var tenant = TenantContext.snapshot();
    var security = SecurityContextHolder.getContext(); var auth = security.getAuthentication();
    var result = f.resolver.resolve(o);
    assertThat(f.business.snapshot()).isEqualTo(state);
    assertThat(TenantContext.snapshot()).isEqualTo(tenant);
    assertThat(SecurityContextHolder.getContext()).isSameAs(security);
    assertThat(SecurityContextHolder.getContext().getAuthentication()).isSameAs(auth);
    return result;
  }
  static List<Long> ids(LegacyApprovalRecipients result) { return result.references().stream().map(r -> r.userId()).toList(); }
  static void assertReference(LegacyApprovalRecipients r, long id, Set<LegacyApprovalRecipients.Group> groups, Entry entry) {
    var ref = r.references().stream().filter(v -> v.userId() == id).findFirst().orElseThrow();
    assertThat(ref.groups()).isEqualTo(groups); assertThat(ref.entry()).isEqualTo(entry);
  }
  void load(String yaml) { f.routes.replace(new java.io.ByteArrayInputStream(yaml.getBytes(StandardCharsets.UTF_8))); }
}
