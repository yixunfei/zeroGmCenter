package com.gmweb.service;

import static com.gmweb.service.LegacyExportApprovalReadException.ReadReason.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.gmweb.repo.LegacyExportApprovalReadStore;
import com.gmweb.repo.LegacyExportApprovalReadStore.*;
import com.gmweb.repo.*;
import com.gmweb.security.AuthorizationService;
import com.gmweb.security.TenantContext;
import com.gmweb.service.LegacyExportApprovalReadException.ReadReason;
import com.gmweb.service.LegacyExportApprovalReadService.QueryParameter;
import com.gmweb.service.LegacyExportApprovalReadService.Request;
import com.gmweb.service.LegacyExportApprovalReadViews.*;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.*;
import java.util.function.Supplier;
import java.util.stream.Stream;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.AuthenticationException;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.transaction.CannotCreateTransactionException;

class LegacyExportApprovalReadServiceTest {
  private static final long TENANT = 41;
  private static final Instant CREATED = Instant.parse("2025-01-02T03:04:05Z");
  private static final Instant NOW = Instant.parse("2026-02-03T04:05:06Z");
  private LegacyExportApprovalReadStore store;
  private AuthorizationService authorization;
  private LegacyExportApprovalReadService service;
  private UsernamePasswordAuthenticationToken user;
  private Set<String> grants;

  @BeforeEach void setup() {
    TenantContext.set(TENANT);
    store = mock(LegacyExportApprovalReadStore.class);
    authorization = mock(AuthorizationService.class);
    grants = new HashSet<>(List.of("export:request", "export:approve", "config:read"));
    when(authorization.has(any(), anyString())).thenAnswer(inv -> grants.contains(inv.getArgument(1)));
    doAnswer(inv -> {
      if (!grants.contains(inv.getArgument(1))) throw new AccessDeniedException("denied");
      return null;
    }).when(authorization).require(any(), anyString());
    when(store.associations(eq(TENANT), anyCollection())).thenAnswer(inv -> {
      Collection<Long> ids = inv.getArgument(1);
      return ids.stream().map(id -> new AssociationRow(id, 0, null, null)).toList();
    });
    service = new LegacyExportApprovalReadService(store, authorization, Clock.fixed(NOW, ZoneOffset.UTC));
    user = new UsernamePasswordAuthenticationToken("alice", null, List.of());
    user.setDetails(TENANT);
  }

  @AfterEach void cleanup() { TenantContext.clear(); }

  private static Request request(QueryParameter... params) {
    return new Request(Arrays.asList(params), List.of(), List.of(), List.of(), false);
  }
  private static QueryParameter p(String name, String value) { return new QueryParameter(name, value); }
  private static ExportRow row(long id, String by, String status, String approval) {
    return new ExportRow(id, by, status, approval, CREATED, null, null);
  }
  private static ScheduleChildRow child(long id, String status, String approval) {
    return new ScheduleChildRow(id, status, approval, CREATED, null, null);
  }
  private static RunRow run(long id, String status) { return new RunRow(id, 8L, status, "EXPORT", 5L, 8L, "EXPORT"); }
  private static AssociationRow linked(RunRow run) { return new AssociationRow(5, 1, run.id(), run); }
  private static void reason(Supplier<?> action, ReadReason expected) {
    assertThatThrownBy(action::get).isInstanceOfSatisfying(LegacyExportApprovalReadException.class, ex -> {
      assertThat(ex.reason()).isEqualTo(expected);
      assertThat(ex.getMessage()).isNull();
      assertThat(ex.getCause()).isNull();
    });
  }

  static Stream<Object> badTenants() {
    return Stream.of("41", 0L, -1L, 42L, 41.5d, new BigDecimal("41.001"),
        new BigInteger("9223372036854775849"), Double.NaN, Double.POSITIVE_INFINITY, new Object());
  }

  @ParameterizedTest @MethodSource("badTenants")
  void rejectsInvalidIdentityTenantBeforeAuthorizationOrStore(Object details) {
    user.setDetails(details);
    assertThatThrownBy(() -> service.pending(user, request(p("limit", "bad")))).isInstanceOf(AuthenticationException.class);
    verifyNoInteractions(authorization, store);
  }

  @Test void rejectsAbsentMismatchedAndAnonymousIdentitiesBeforeEverythingElse() {
    user.setDetails(null);
    assertThatThrownBy(() -> service.detail(user, "bad", Request.empty())).isInstanceOf(AuthenticationException.class);
    user.setDetails(TENANT); TenantContext.clear();
    assertThatThrownBy(() -> service.detail(user, "bad", Request.empty())).isInstanceOf(AuthenticationException.class);
    TenantContext.set(TENANT);
    Authentication anonymous = new AnonymousAuthenticationToken("key", "anonymousUser",
        List.of(new SimpleGrantedAuthority("ROLE_ANONYMOUS")));
    assertThatThrownBy(() -> service.pending(anonymous, Request.empty())).isInstanceOf(AuthenticationException.class);
    assertThatThrownBy(() -> service.pending(null, Request.empty())).isInstanceOf(AuthenticationException.class);
    var unauthenticated = new UsernamePasswordAuthenticationToken("alice", "password");
    assertThatThrownBy(() -> service.pending(unauthenticated, Request.empty())).isInstanceOf(AuthenticationException.class);
    var blank = new UsernamePasswordAuthenticationToken("  ", null, List.of()); blank.setDetails(TENANT);
    assertThatThrownBy(() -> service.pending(blank, Request.empty())).isInstanceOf(AuthenticationException.class);
    Authentication noName = mock(Authentication.class);
    when(noName.isAuthenticated()).thenReturn(true);
    assertThatThrownBy(() -> service.pending(noName, Request.empty())).isInstanceOf(AuthenticationException.class);
    verifyNoInteractions(authorization, store);
  }

  @Test void acceptsOnlyExactInRangeNumericTenantAndPassesItExplicitly() {
    for (Object details : List.of(41, 41L, new BigInteger("41"), new BigDecimal("41.0"), 41d)) {
      user.setDetails(details);
      service.pending(user, Request.empty());
    }
    verify(store, times(5)).pendingPage(TENANT, 0, 21, null, null);
  }

  @Test void requiredPermissionAlwaysPrecedesMalformedInputAndStoreForAllEntrances() {
    grants.clear();
    assertThatThrownBy(() -> service.pending(user, request(p("limit", "-1")))).isInstanceOf(AccessDeniedException.class);
    assertThatThrownBy(() -> service.detail(user, "bad", request(p("x", "y")))).isInstanceOf(AccessDeniedException.class);
    assertThatThrownBy(() -> service.schedule(user, "bad", "bad", Request.empty())).isInstanceOf(AccessDeniedException.class);
    grants.addAll(List.of("export:request", "config:read"));
    assertThatThrownBy(() -> service.pending(user, Request.empty())).isInstanceOf(AccessDeniedException.class);
    grants.clear(); grants.addAll(List.of("export:approve", "export:request"));
    assertThatThrownBy(() -> service.schedule(user, "1", "1", Request.empty())).isInstanceOf(AccessDeniedException.class);
    verifyNoInteractions(store);
  }

  @Test void permissionsAreReloadedOnEveryPageAndRevocationIsReal() {
    service.pending(user, Request.empty());
    grants.remove("export:approve");
    assertThatThrownBy(() -> service.pending(user, request(p("afterId", "1")))).isInstanceOf(AccessDeniedException.class);
    verify(authorization, times(2)).require(user, "export:approve");
    verify(store, times(1)).pendingPage(anyLong(), anyLong(), anyInt(), any(), any());
  }

  @Test void actualAuthorizationServiceObservesRevokedRolePermissionOnNextPage() {
    var users = mock(UserRepository.class); var members = mock(TenantMemberRepository.class);
    var assignments = mock(MemberRoleAssignmentRepository.class); var roles = mock(RoleRepository.class);
    var rolePermissions = mock(RolePermissionRepository.class); var permissions = mock(PermissionRepository.class);
    var scopes = mock(ResourceScopeRepository.class);
    var account = new com.gmweb.model.User(); account.setId(1L); account.setRole("OPERATOR");
    var role = new com.gmweb.model.Role(); role.setId(2L);
    var grant = new com.gmweb.model.RolePermission(); grant.setPermissionId(3L);
    var permission = new com.gmweb.model.Permission(); permission.setId(3L);
    var active = new AtomicBoolean(true);
    when(users.findByUsernameAndTenantId("alice", TENANT)).thenReturn(Optional.of(account));
    when(members.findByTenantIdAndUserIdAndEnabledTrue(TENANT, 1L)).thenReturn(Optional.empty());
    when(roles.findByRoleKeyAndTenantIdIsNull("OPERATOR")).thenReturn(Optional.of(role));
    when(rolePermissions.findByRoleId(2L)).thenAnswer(ignored -> active.get() ? List.of(grant) : List.of());
    when(permissions.findByPermissionKeyAndEnabledTrue("export:approve")).thenReturn(Optional.of(permission));
    var realAuthorization = new AuthorizationService(users, members, assignments, roles, rolePermissions, permissions, scopes);
    var reader = new LegacyExportApprovalReadService(store, realAuthorization, Clock.fixed(NOW, ZoneOffset.UTC));
    reader.pending(user, Request.empty());
    active.set(false);
    assertThatThrownBy(() -> reader.pending(user, request(p("afterId", "1")))).isInstanceOf(AccessDeniedException.class);
    verify(rolePermissions, times(2)).findByRoleId(2L);
    verify(store, times(1)).pendingPage(anyLong(), anyLong(), anyInt(), any(), any());
  }

  static Stream<Arguments> badNumbers() {
    List<Arguments> cases = new ArrayList<>();
    for (String name : List.of("afterId", "limit", "runId")) {
      ReadReason reason = switch (name) { case "afterId" -> INVALID_AFTER_ID; case "limit" -> INVALID_LIMIT; default -> INVALID_RUN_ID; };
      for (String value : Arrays.asList(null, "", " ", "0", "00", "01", "+1", "-1", "1 ", " 1", "1.0", "１", "9223372036854775808"))
        cases.add(Arguments.of(name, value, reason));
    }
    cases.add(Arguments.of("limit", "101", INVALID_LIMIT));
    return cases.stream();
  }

  @ParameterizedTest @MethodSource("badNumbers")
  void rejectsNonCanonicalNumbersWithoutCallingStore(String name, String value, ReadReason expected) {
    reason(() -> service.pending(user, request(p(name, value))), expected);
    verifyNoInteractions(store);
  }

  static Stream<String> badPaths() {
    return Stream.of("", "0", "01", "+1", "-1", "1 ", " 1", "1.0", "１", "9223372036854775808");
  }

  @ParameterizedTest @MethodSource("badPaths")
  void rejectsBadPathsAfterAuthorization(String path) {
    reason(() -> service.detail(user, path, Request.empty()), INVALID_PATH_ID);
    reason(() -> service.schedule(user, path, "1", Request.empty()), INVALID_PATH_ID);
    reason(() -> service.schedule(user, "1", path, Request.empty()), INVALID_PATH_ID);
    verifyNoInteractions(store);
  }

  static Stream<String> badRequesters() {
    return Stream.of("", " ", " a", "a ", "\u00a0a", "a\u202f", "a\n", "a\u007f", "a".repeat(101));
  }

  @ParameterizedTest @MethodSource("badRequesters")
  void requesterIsNotTrimmedOrRepaired(String value) {
    reason(() -> service.pending(user, request(p("requestedBy", value))), INVALID_REQUESTED_BY);
    verifyNoInteractions(store);
  }

  @Test void unknownDuplicateBodyAndEveryRawScopeHeaderAreRejected() {
    reason(() -> service.pending(user, request(p("tenantId", "41"))), UNKNOWN_PARAMETER);
    reason(() -> service.pending(user, request(p("limit", "1"), p("limit", "2"))), DUPLICATE_PARAMETER);
    reason(() -> service.pending(user, request(p("requestedBy", null))), INVALID_REQUESTED_BY);
    reason(() -> service.detail(user, "1", request(p("limit", "1"))), UNKNOWN_PARAMETER);
    reason(() -> service.schedule(user, "1", "1", request(p("runId", "1"))), UNKNOWN_PARAMETER);
    Request body = new Request(List.of(), List.of(), List.of(), List.of(), true);
    reason(() -> service.pending(user, body), BODY_NOT_ALLOWED);
    for (int i = 0; i < 3; i++) {
      List<String> nonempty = Arrays.asList("", " ");
      Request headers = new Request(List.of(), i == 0 ? nonempty : List.of(),
          i == 1 ? nonempty : List.of(), i == 2 ? nonempty : List.of(), false);
      reason(() -> service.detail(user, "1", headers), UNSUPPORTED_SCOPE_HEADER);
    }
    verifyNoInteractions(store);
  }

  @Test void keysetUsesLimitPlusOneAndExpandsOnlyReturnedRowsInOneBatch() {
    List<ExportRow> rows = new ArrayList<>();
    for (int i = 1; i <= 101; i++) rows.add(row(i, "alice", "PENDING_APPROVAL", "PENDING"));
    when(store.pendingPage(TENANT, 7, 101, "alice", null)).thenReturn(rows);
    Page page = service.pending(user, request(p("afterId", "7"), p("limit", "100"), p("requestedBy", "alice")));
    assertThat(page.items()).hasSize(100); assertThat(page.hasMore()).isTrue();
    assertThat(page.nextAfterId()).isEqualTo(100L); assertThat(page.observationTime()).isEqualTo(NOW);
    @SuppressWarnings("unchecked") var ids = org.mockito.ArgumentCaptor.forClass(Collection.class);
    verify(store, times(1)).associations(eq(TENANT), ids.capture());
    assertThat(ids.getValue()).hasSize(100).contains(1L, 100L).doesNotContain(101L);
    verify(store).pendingPage(TENANT, 7, 101, "alice", null);
  }

  @Test void emptyAndLastPageHaveNoCursorAndTheExtraRowIsNotValidated() {
    when(store.pendingPage(TENANT, 0, 2, null, null)).thenReturn(List.of(
        row(1, null, "PENDING_APPROVAL", "PENDING"), row(2, "bad", "broken", "bad")));
    Page first = service.pending(user, request(p("limit", "1")));
    assertThat(first.items()).hasSize(1); assertThat(first.hasMore()).isTrue(); assertThat(first.nextAfterId()).isEqualTo(1L);
    when(store.pendingPage(TENANT, 1, 2, null, null)).thenReturn(List.of(row(3, null, "PENDING_APPROVAL", "PENDING")));
    Page last = service.pending(user, request(p("afterId", "1"), p("limit", "1")));
    assertThat(last.hasMore()).isFalse(); assertThat(last.nextAfterId()).isNull();
    Page empty = service.pending(user, Request.empty());
    assertThat(empty.items()).isEmpty(); assertThat(empty.hasMore()).isFalse(); assertThat(empty.nextAfterId()).isNull();
    verify(store, never()).associations(eq(TENANT), eq(List.of(2L)));
  }

  @Test void anyCorruptReturnedAssociationRejectsTheWholePage() {
    when(store.pendingPage(TENANT, 0, 21, null, null)).thenReturn(List.of(
        row(4, "alice", "PENDING_APPROVAL", "PENDING"), row(5, "bob", "PENDING_APPROVAL", "PENDING")));
    when(store.associations(TENANT, List.of(4L, 5L))).thenReturn(List.of(
        new AssociationRow(4, 0, null, null), new AssociationRow(5, 2, 11L, null)));
    reason(() -> service.pending(user, Request.empty()), SCHEDULE_LINK_AMBIGUOUS);
    verify(store, times(1)).associations(TENANT, List.of(4L, 5L));
  }

  @Test void runFilterValidatesNonPendingChildAndAnchorBeforeFetchingEvenAnEmptyPage() {
    RunRow run = run(11, "UNKNOWN");
    when(store.runById(TENANT, 11)).thenReturn(Optional.of(run));
    when(store.scheduleChild(TENANT, 5)).thenReturn(Optional.of(child(5, "SUCCEEDED", "NOT_REQUIRED")));
    when(store.associations(TENANT, List.of(5L))).thenReturn(List.of(linked(run)));
    Page page = service.pending(user, request(p("runId", "11"), p("requestedBy", "alice"), p("limit", "1")));
    assertThat(page.items()).isEmpty();
    var order = inOrder(store);
    order.verify(store).runById(TENANT, 11); order.verify(store).scheduleChild(TENANT, 5);
    order.verify(store).associations(TENANT, List.of(5L)); order.verify(store).pendingPage(TENANT, 0, 2, "alice", 5L);
    verify(store, never()).runByJob(anyLong(), anyLong(), anyLong());
  }

  @Test void badRunFilterCannotBeDisguisedAsAnEmptyPage() {
    when(store.runById(TENANT, 11)).thenReturn(Optional.of(run(11, "UNKNOWN")));
    when(store.scheduleChild(TENANT, 5)).thenReturn(Optional.of(child(5, "SUCCEEDED", "NOT_REQUIRED")));
    when(store.associations(TENANT, List.of(5L))).thenReturn(List.of(new AssociationRow(5, 2, 11L, null)));
    reason(() -> service.pending(user, request(p("runId", "11"))), SCHEDULE_LINK_AMBIGUOUS);
    verify(store, never()).pendingPage(anyLong(), anyLong(), anyInt(), any(), any());
  }

  @Test void detailVisibilityUsesCurrentPermissionsAndExactOwnerBeforeStateChecks() {
    grants.remove("export:approve");
    when(store.detail(TENANT, 5)).thenReturn(Optional.of(row(5, "alice", "SUCCEEDED", "NOT_REQUIRED")));
    assertThat(service.detail(user, "5", Request.empty()).requestedBy()).isEqualTo("alice");
    when(store.detail(TENANT, 5)).thenReturn(Optional.of(row(5, "Alice", "bad", "bad")));
    reason(() -> service.detail(user, "5", Request.empty()), NOT_FOUND);
    grants.add("export:approve");
    when(store.detail(TENANT, 5)).thenReturn(Optional.of(row(5, "alice", "bad", "bad")));
    reason(() -> service.detail(user, "5", Request.empty()), CHILD_STATE_UNRECOGNIZED);
    when(store.detail(TENANT, 5)).thenReturn(Optional.of(row(5, "Alice", "SUCCEEDED", "APPROVED")));
    assertThat(service.detail(user, "5", Request.empty()).requestedBy()).isEqualTo("Alice");
    when(store.detail(TENANT, 5)).thenReturn(Optional.of(row(5, null, "SUCCEEDED", "APPROVED")));
    assertThat(service.detail(user, "5", Request.empty()).requestedBy()).isNull();
    grants.remove("export:request");
    for (String state : Arrays.asList(null, "", "NOT_REQUIRED", "approved", "bad")) {
      when(store.detail(TENANT, 5)).thenReturn(Optional.of(row(5, "alice", "bad", state)));
      reason(() -> service.detail(user, "5", Request.empty()), NOT_FOUND);
    }
    verify(store, never()).detail(anyLong(), eq(0L));
  }

  @Test void detailMissingAndWrongTenantAreIndistinguishable() {
    reason(() -> service.detail(user, "5", Request.empty()), NOT_FOUND);
    verify(store).detail(TENANT, 5);
    verify(store, never()).associations(anyLong(), anyCollection());
  }

  static Stream<Arguments> validPairs() {
    List<Arguments> pairs = new ArrayList<>();
    pairs.add(Arguments.of("PENDING_APPROVAL", "PENDING"));
    for (String s : List.of("PENDING", "RUNNING", "SUCCEEDED", "FAILED", "EXPIRED"))
      for (String a : List.of("APPROVED", "NOT_REQUIRED")) pairs.add(Arguments.of(s, a));
    pairs.add(Arguments.of("REJECTED", "REJECTED")); pairs.add(Arguments.of("REJECTED", "EXPIRED"));
    return pairs.stream();
  }

  @ParameterizedTest @MethodSource("validPairs")
  void ownerMayReadEveryLegalPair(String status, String approval) {
    when(store.detail(TENANT, 5)).thenReturn(Optional.of(row(5, "alice", status, approval)));
    Detail result = service.detail(user, "5", Request.empty());
    assertThat(result.status()).isEqualTo(status); assertThat(result.approvalState()).isEqualTo(approval);
    assertThat(result.observationTime()).isEqualTo(NOW);
  }

  static Stream<Arguments> invalidPairs() {
    Set<String> legal = new HashSet<>();
    validPairs().forEach(pair -> legal.add(pair.get()[0] + "/" + pair.get()[1]));
    List<Arguments> invalid = new ArrayList<>();
    for (String status : List.of("PENDING_APPROVAL", "PENDING", "RUNNING", "SUCCEEDED", "FAILED", "EXPIRED", "REJECTED"))
      for (String approval : List.of("PENDING", "APPROVED", "NOT_REQUIRED", "REJECTED", "EXPIRED"))
        if (!legal.contains(status + "/" + approval)) invalid.add(Arguments.of(status, approval));
    return invalid.stream();
  }

  @ParameterizedTest @MethodSource("invalidPairs")
  void everyOtherKnownPairIsInconsistent(String status, String approval) {
    when(store.detail(TENANT, 5)).thenReturn(Optional.of(row(5, "alice", status, approval)));
    reason(() -> service.detail(user, "5", Request.empty()), CHILD_STATE_INCONSISTENT);
    verify(store, never()).associations(anyLong(), anyCollection());
  }

  @Test void unknownAxesInconsistentPairsAndMissingCreatedAtHaveDistinctPriority() {
    for (ExportRow row : List.of(row(5, "alice", "PENDING", "PENDING"), row(5, "alice", "REJECTED", "APPROVED"))) {
      when(store.detail(TENANT, 5)).thenReturn(Optional.of(row));
      reason(() -> service.detail(user, "5", Request.empty()), CHILD_STATE_INCONSISTENT);
    }
    when(store.detail(TENANT, 5)).thenReturn(Optional.of(row(5, "alice", null, "PENDING")));
    reason(() -> service.detail(user, "5", Request.empty()), CHILD_STATE_UNRECOGNIZED);
    when(store.detail(TENANT, 5)).thenReturn(Optional.of(new ExportRow(5, "alice", "REJECTED", "EXPIRED", null, null, null)));
    reason(() -> service.detail(user, "5", Request.empty()), CHILD_METADATA_INVALID);
    verify(store, never()).associations(anyLong(), anyCollection());
  }

  @Test void associationZeroOneMultipleAndChangedFactsAreClassified() {
    when(store.detail(TENANT, 5)).thenReturn(Optional.of(row(5, "alice", "REJECTED", "REJECTED")));
    assertThat(service.detail(user, "5", Request.empty()).schedule()).isEqualTo(new Schedule("NOT_LINKED", "SCHEDULE_NOT_LINKED", null, null));
    RunRow good = run(11, "UNKNOWN");
    when(store.associations(TENANT, List.of(5L))).thenReturn(List.of(linked(good)));
    Detail linked = service.detail(user, "5", Request.empty());
    assertThat(linked.schedule()).isEqualTo(new Schedule("LINKED", null, 11L, "UNKNOWN"));
    assertThat(linked.manualReviewRequired()).isTrue();
    when(store.associations(TENANT, List.of(5L))).thenReturn(List.of(new AssociationRow(5, 2, 11L, null)));
    reason(() -> service.detail(user, "5", Request.empty()), SCHEDULE_LINK_AMBIGUOUS);
    List<AssociationRow> changed = List.of(new AssociationRow(5, 1, 11L, null),
        new AssociationRow(5, 1, 12L, good),
        new AssociationRow(5, 1, 11L, new RunRow(11, 8L, "UNKNOWN", "export", 5L, 8L, "EXPORT")),
        new AssociationRow(5, 1, 11L, new RunRow(11, 8L, "UNKNOWN", "EXPORT", 6L, 8L, "EXPORT")));
    for (AssociationRow fact : changed) {
      when(store.associations(TENANT, List.of(5L))).thenReturn(List.of(fact));
      reason(() -> service.detail(user, "5", Request.empty()), SCHEDULE_LINK_CHANGED);
    }
  }

  @Test void parentValidationOrderAndTenantScopedMissingChildAreEnforced() {
    List<RunRow> broken = List.of(
        new RunRow(11, 8L, "bad", "bad", null, null, "bad"),
        new RunRow(11, 8L, "bad", "bad", null, 8L, null),
        new RunRow(11, 8L, "bad", "bad", null, 8L, "EXPORT"),
        new RunRow(11, 8L, "RUNNING", "bad", null, 8L, "EXPORT"),
        new RunRow(11, 8L, "RUNNING", "EXPORT", 0L, 8L, "EXPORT"));
    List<ReadReason> reasons = List.of(SCHEDULE_LINK_JOB_MISSING, SCHEDULE_JOB_NOT_EXPORT, RUN_STATE_UNRECOGNIZED,
        SCHEDULE_RUN_NOT_EXPORT, SCHEDULE_RUN_CHILD_MISSING);
    for (int i = 0; i < broken.size(); i++) {
      when(store.runByJob(TENANT, 8, 11)).thenReturn(Optional.of(broken.get(i)));
      reason(() -> service.schedule(user, "8", "11", Request.empty()), reasons.get(i));
    }
    when(store.runByJob(TENANT, 8, 11)).thenReturn(Optional.of(run(11, "RUNNING")));
    reason(() -> service.schedule(user, "8", "11", Request.empty()), CHILD_NOT_IN_TENANT);
    verify(store).scheduleChild(TENANT, 5);
    verify(store, never()).detail(anyLong(), anyLong());
  }

  @Test void scheduleRequiresCurrentUniqueAnchorAndNeverRevealsRequester() {
    RunRow good = run(11, "SUCCEEDED");
    when(store.runByJob(TENANT, 8, 11)).thenReturn(Optional.of(good));
    when(store.scheduleChild(TENANT, 5)).thenReturn(Optional.of(child(5, "REJECTED", "EXPIRED")));
    reason(() -> service.schedule(user, "8", "11", Request.empty()), SCHEDULE_LINK_CHANGED);
    when(store.associations(TENANT, List.of(5L))).thenReturn(List.of(new AssociationRow(5, 2, 11L, null)));
    reason(() -> service.schedule(user, "8", "11", Request.empty()), SCHEDULE_LINK_AMBIGUOUS);
    when(store.associations(TENANT, List.of(5L))).thenReturn(List.of(linked(run(12, "SUCCEEDED"))));
    reason(() -> service.schedule(user, "8", "11", Request.empty()), SCHEDULE_LINK_CHANGED);
    when(store.associations(TENANT, List.of(5L))).thenReturn(List.of(linked(good)));
    ScheduleSummary result = service.schedule(user, "8", "11", Request.empty());
    assertThat(result.observationTime()).isEqualTo(NOW); assertThat(result.manualReviewRequired()).isFalse();
    assertThat(result.schedule().parentStatus()).isEqualTo("SUCCEEDED");
    reason(() -> service.schedule(user, "9", "11", Request.empty()), NOT_FOUND);
    verify(store).runByJob(TENANT, 9, 11);
  }

  static Stream<Arguments> runStates() {
    List<Arguments> result = new ArrayList<>();
    for (String value : List.of("QUEUED", "RUNNING", "SUBMITTING", "SUBMITTED", "CANCELLING", "SUCCEEDED",
        "FAILED", "UNKNOWN", "CANCELLED", "CANCELLED_WITH_CHILD")) result.add(Arguments.of(value, true));
    for (String value : Arrays.asList(null, "", "unknown", "UNKNOWN ", "OTHER")) result.add(Arguments.of(value, false));
    return result.stream();
  }

  @ParameterizedTest @MethodSource("runStates")
  void onlyExactRunStatesAreAccepted(String status, boolean valid) {
    RunRow run = run(11, status);
    when(store.runByJob(TENANT, 8, 11)).thenReturn(Optional.of(run));
    if (!valid) {
      reason(() -> service.schedule(user, "8", "11", Request.empty()), RUN_STATE_UNRECOGNIZED);
      verify(store, never()).scheduleChild(anyLong(), anyLong());
      return;
    }
    when(store.scheduleChild(TENANT, 5)).thenReturn(Optional.of(child(5, "SUCCEEDED", "NOT_REQUIRED")));
    when(store.associations(TENANT, List.of(5L))).thenReturn(List.of(linked(run)));
    ScheduleSummary result = service.schedule(user, "8", "11", Request.empty());
    assertThat(result.schedule().parentStatus()).isEqualTo(status);
    assertThat(result.manualReviewRequired()).isEqualTo("UNKNOWN".equals(status));
  }

  @Test void jobAndRunFailuresOnAnExistingAssociationAreNotHidden() {
    when(store.detail(TENANT, 5)).thenReturn(Optional.of(row(5, "alice", "PENDING_APPROVAL", "PENDING")));
    for (var test : List.of(
        Map.entry(new RunRow(11, 8L, "bad", "EXPORT", 5L, null, null), SCHEDULE_LINK_JOB_MISSING),
        Map.entry(new RunRow(11, 8L, "bad", "EXPORT", 5L, 8L, "export"), SCHEDULE_JOB_NOT_EXPORT),
        Map.entry(new RunRow(11, 8L, "bad", "EXPORT", 5L, 8L, "EXPORT"), RUN_STATE_UNRECOGNIZED))) {
      when(store.associations(TENANT, List.of(5L))).thenReturn(List.of(linked(test.getKey())));
      reason(() -> service.detail(user, "5", Request.empty()), test.getValue());
    }
  }

  @Test void originalInfrastructureAndProgrammingExceptionsPropagateByIdentity() {
    for (RuntimeException failure : List.of(new DataAccessResourceFailureException("private"),
        new CannotCreateTransactionException("private"), new IllegalArgumentException("private"), new IllegalStateException("private"))) {
      doThrow(failure).when(store).detail(TENANT, 5);
      assertThatThrownBy(() -> service.detail(user, "5", Request.empty())).isSameAs(failure);
    }
    RuntimeException failure = new DataAccessResourceFailureException("permission source");
    when(authorization.has(user, "export:request")).thenThrow(failure);
    assertThatThrownBy(() -> service.detail(user, "bad", Request.empty())).isSameAs(failure);
  }

  @Test void dtoJsonKeysNullsAndCollectionsAreExplicitAndImmutable() throws Exception {
    Instant deadline = Instant.parse("2024-01-01T00:00:00Z");
    when(store.detail(TENANT, 5)).thenReturn(Optional.of(new ExportRow(5, "alice", "REJECTED", "REJECTED", CREATED, null, deadline)));
    Detail detail = service.detail(user, "5", Request.empty());
    assertThat(detail.approvalValidUntil()).isEqualTo(deadline);
    List<Item> source = new ArrayList<>();
    source.add(new Item(5, null, "REJECTED", "REJECTED", CREATED, null, deadline, false, detail.schedule()));
    Page page = new Page(source, false, null, NOW); source.clear();
    assertThat(page.items()).hasSize(1);
    assertThatThrownBy(() -> page.items().clear()).isInstanceOf(UnsupportedOperationException.class);
    ObjectMapper mapper = new ObjectMapper().findAndRegisterModules().setSerializationInclusion(JsonInclude.Include.NON_NULL);
    JsonNode pageJson = mapper.valueToTree(page);
    assertThat(keys(pageJson)).containsExactlyInAnyOrder("items", "hasMore", "nextAfterId", "observationTime");
    assertThat(pageJson.get("nextAfterId").isNull()).isTrue();
    JsonNode item = pageJson.get("items").get(0);
    assertThat(keys(item)).containsExactlyInAnyOrder("exportId", "requestedBy", "status", "approvalState", "createdAt",
        "approvalDecidedAt", "approvalValidUntil", "manualReviewRequired", "schedule");
    assertThat(item.get("requestedBy").isNull()).isTrue(); assertThat(item.get("approvalDecidedAt").isNull()).isTrue();
    assertThat(keys(item.get("schedule"))).containsExactlyInAnyOrder("linkState", "reasonCode", "runId", "parentStatus");
    assertThat(item.get("schedule").get("runId").isNull()).isTrue();
    JsonNode detailJson = mapper.valueToTree(detail);
    assertThat(keys(detailJson)).containsExactlyInAnyOrder("exportId", "requestedBy", "status", "approvalState", "createdAt",
        "approvalDecidedAt", "approvalValidUntil", "manualReviewRequired", "schedule", "observationTime");
    ScheduleSummary summary = new ScheduleSummary(5, "REJECTED", "REJECTED", CREATED, null, deadline, false, detail.schedule(), NOW);
    assertThat(keys(mapper.valueToTree(summary))).containsExactlyInAnyOrder("exportId", "status", "approvalState", "createdAt",
        "approvalDecidedAt", "approvalValidUntil", "manualReviewRequired", "schedule", "observationTime");
    assertThat(mapper.valueToTree(summary).has("requestedBy")).isFalse();
  }

  private static List<String> keys(JsonNode node) { List<String> keys = new ArrayList<>(); node.fieldNames().forEachRemaining(keys::add); return keys; }
}
