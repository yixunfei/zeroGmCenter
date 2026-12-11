package com.gmweb.service;

import static com.gmweb.service.LegacyExportApprovalReadException.ReadReason.*;

import com.gmweb.repo.LegacyExportApprovalReadStore;
import com.gmweb.repo.LegacyExportApprovalReadStore.AssociationRow;
import com.gmweb.repo.LegacyExportApprovalReadStore.ExportRow;
import com.gmweb.repo.LegacyExportApprovalReadStore.RunRow;
import com.gmweb.repo.LegacyExportApprovalReadStore.ScheduleChildRow;
import com.gmweb.security.AuthorizationService;
import com.gmweb.security.TenantContext;
import com.gmweb.service.LegacyExportApprovalReadException.ReadReason;
import com.gmweb.service.LegacyExportApprovalReadViews.*;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.authentication.AuthenticationCredentialsNotFoundException;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** Read-only orchestration; HTTP binding and filter behavior belong to the later adapter. */
@Service
public class LegacyExportApprovalReadService {
  private static final Set<String> PARAMETERS = Set.of("afterId", "limit", "requestedBy", "runId");
  private static final Set<String> CHILD_STATES = Set.of(
      "PENDING_APPROVAL", "PENDING", "RUNNING", "SUCCEEDED", "FAILED", "EXPIRED", "REJECTED");
  private static final Set<String> APPROVAL_STATES = Set.of(
      "PENDING", "APPROVED", "NOT_REQUIRED", "REJECTED", "EXPIRED");
  private static final Set<String> APPROVER_STATES = Set.of("PENDING", "APPROVED", "REJECTED", "EXPIRED");
  private static final Set<String> RUN_STATES = Set.of("QUEUED", "RUNNING", "SUBMITTING", "SUBMITTED",
      "CANCELLING", "SUCCEEDED", "FAILED", "UNKNOWN", "CANCELLED", "CANCELLED_WITH_CHILD");

  private final LegacyExportApprovalReadStore store;
  private final AuthorizationService authorization;
  private final Clock clock;

  @Autowired
  public LegacyExportApprovalReadService(LegacyExportApprovalReadStore store, AuthorizationService authorization,
      ObjectProvider<Clock> clocks) {
    this(store, authorization, clocks.getIfAvailable(Clock::systemUTC));
  }

  public LegacyExportApprovalReadService(LegacyExportApprovalReadStore store,
      AuthorizationService authorization, Clock clock) {
    this.store = Objects.requireNonNull(store);
    this.authorization = Objects.requireNonNull(authorization);
    this.clock = Objects.requireNonNull(clock);
  }

  /** One raw occurrence, allowing a future adapter to retain duplicate query names. */
  public record QueryParameter(String name, String value) {}

  /** Header lists retain every occurrence; bodyNonEmpty is an observation, not an HTTP reader. */
  public record Request(List<QueryParameter> query, List<String> gameHeaders,
      List<String> environmentHeaders, List<String> zoneHeaders, boolean bodyNonEmpty) {
    public Request {
      query = immutableCopy(query);
      gameHeaders = immutableCopy(gameHeaders);
      environmentHeaders = immutableCopy(environmentHeaders);
      zoneHeaders = immutableCopy(zoneHeaders);
    }
    private static <T> List<T> immutableCopy(List<T> values) {
      return Collections.unmodifiableList(new ArrayList<>(values));
    }
    public static Request empty() { return new Request(List.of(), List.of(), List.of(), List.of(), false); }
  }

  private record Identity(long tenant, String username) {}
  private record Filters(long afterId, int limit, String requestedBy, Long runId) {}
  private record Parent(ScheduleChildRow child, Schedule schedule) {}

  @Transactional(readOnly = true)
  public Page pending(Authentication authentication, Request request) {
    Identity identity = identity(authentication);
    authorization.require(authentication, "export:approve");
    Map<String, String> parameters = parameters(request, PARAMETERS);
    Filters filters = filters(parameters);
    Long childId = null;
    if (filters.runId() != null) {
      RunRow run = store.runById(identity.tenant(), filters.runId()).orElseThrow(() -> error(NOT_FOUND));
      childId = parent(identity.tenant(), run).child().id();
    }
    List<ExportRow> rows = store.pendingPage(identity.tenant(), filters.afterId(), filters.limit() + 1,
        filters.requestedBy(), childId);
    boolean hasMore = rows.size() > filters.limit();
    List<ExportRow> visible = rows.subList(0, Math.min(rows.size(), filters.limit()));
    for (ExportRow row : visible) validateChild(row.status(), row.approvalState(), row.createdAt());
    Map<Long, AssociationRow> associations = associations(identity.tenant(), visible.stream().map(ExportRow::id).toList());
    List<Item> items = new ArrayList<>();
    for (ExportRow row : visible) {
      Schedule schedule = schedule(associations.get(row.id()), row.id(), null, null);
      items.add(new Item(row.id(), row.requestedBy(), row.status(), row.approvalState(), row.createdAt(),
          row.approvalDecidedAt(), row.approvalValidUntil(), manual(schedule), schedule));
    }
    Long next = hasMore ? visible.get(visible.size() - 1).id() : null;
    return new Page(items, hasMore, next, clock.instant());
  }

  @Transactional(readOnly = true)
  public Detail detail(Authentication authentication, String exportId, Request request) {
    Identity identity = identity(authentication);
    boolean canRequest = authorization.has(authentication, "export:request");
    boolean canApprove = authorization.has(authentication, "export:approve");
    if (!canRequest && !canApprove) throw new AccessDeniedException("Permission denied");
    parameters(request, Set.of());
    long id = positiveDecimal(exportId, INVALID_PATH_ID);
    ExportRow row = store.detail(identity.tenant(), id).orElseThrow(() -> error(NOT_FOUND));
    boolean owner = canRequest && identity.username().equals(row.requestedBy());
    if (!owner && !(canApprove && contains(APPROVER_STATES, row.approvalState()))) throw error(NOT_FOUND);
    validateChild(row.status(), row.approvalState(), row.createdAt());
    Schedule schedule = schedule(associations(identity.tenant(), List.of(row.id())).get(row.id()), row.id(), null, null);
    return new Detail(row.id(), owner ? identity.username() : row.requestedBy(), row.status(), row.approvalState(),
        row.createdAt(), row.approvalDecidedAt(), row.approvalValidUntil(), manual(schedule), schedule, clock.instant());
  }

  @Transactional(readOnly = true)
  public ScheduleSummary schedule(Authentication authentication, String jobId, String runId, Request request) {
    Identity identity = identity(authentication);
    authorization.require(authentication, "config:read");
    parameters(request, Set.of());
    long job = positiveDecimal(jobId, INVALID_PATH_ID);
    long run = positiveDecimal(runId, INVALID_PATH_ID);
    RunRow row = store.runByJob(identity.tenant(), job, run).orElseThrow(() -> error(NOT_FOUND));
    Parent parent = parent(identity.tenant(), row);
    ScheduleChildRow child = parent.child();
    return new ScheduleSummary(child.id(), child.status(), child.approvalState(), child.createdAt(),
        child.approvalDecidedAt(), child.approvalValidUntil(), manual(parent.schedule()), parent.schedule(), clock.instant());
  }

  private Parent parent(long tenant, RunRow run) {
    validateJobAndRun(run);
    if (!"EXPORT".equals(run.type())) throw error(SCHEDULE_RUN_NOT_EXPORT);
    if (run.childId() == null || run.childId() <= 0) throw error(SCHEDULE_RUN_CHILD_MISSING);
    ScheduleChildRow child = store.scheduleChild(tenant, run.childId()).orElseThrow(() -> error(CHILD_NOT_IN_TENANT));
    validateChild(child.status(), child.approvalState(), child.createdAt());
    AssociationRow association = associations(tenant, List.of(child.id())).get(child.id());
    return new Parent(child, schedule(association, child.id(), run.id(), run.jobId()));
  }

  private Map<Long, AssociationRow> associations(long tenant, List<Long> ids) {
    if (ids.isEmpty()) return Map.of();
    Map<Long, AssociationRow> result = new HashMap<>();
    for (AssociationRow row : store.associations(tenant, ids)) {
      if (result.put(row.childId(), row) != null) throw new IllegalStateException("Duplicate association fact");
    }
    for (Long id : ids) if (!result.containsKey(id)) throw new IllegalStateException("Missing association fact");
    return result;
  }

  private Schedule schedule(AssociationRow association, long childId, Long expectedRun, Long expectedJob) {
    if (association.count() > 1) throw error(SCHEDULE_LINK_AMBIGUOUS);
    if (association.count() == 0 && expectedRun == null)
      return new Schedule("NOT_LINKED", "SCHEDULE_NOT_LINKED", null, null);
    RunRow run = association.run();
    if (association.count() != 1 || association.anchorId() == null || run == null
        || run.id() != association.anchorId() || (expectedRun != null && run.id() != expectedRun)
        || !"EXPORT".equals(run.type()) || !Objects.equals(run.childId(), childId)
        || (expectedRun != null && !Objects.equals(run.jobId(), expectedJob))) throw error(SCHEDULE_LINK_CHANGED);
    validateJobAndRun(run);
    return new Schedule("LINKED", null, run.id(), run.status());
  }

  private static void validateJobAndRun(RunRow run) {
    if (run.foundJobId() == null) throw error(SCHEDULE_LINK_JOB_MISSING);
    if (!"EXPORT".equals(run.taskType())) throw error(SCHEDULE_JOB_NOT_EXPORT);
    if (!contains(RUN_STATES, run.status())) throw error(RUN_STATE_UNRECOGNIZED);
  }

  private static void validateChild(String status, String approval, Instant createdAt) {
    if (!contains(CHILD_STATES, status) || !contains(APPROVAL_STATES, approval)) throw error(CHILD_STATE_UNRECOGNIZED);
    boolean valid = switch (status) {
      case "PENDING_APPROVAL" -> "PENDING".equals(approval);
      case "REJECTED" -> "REJECTED".equals(approval) || "EXPIRED".equals(approval);
      default -> "APPROVED".equals(approval) || "NOT_REQUIRED".equals(approval);
    };
    if (!valid) throw error(CHILD_STATE_INCONSISTENT);
    if (createdAt == null) throw error(CHILD_METADATA_INVALID);
  }

  private static boolean contains(Set<String> values, String value) { return value != null && values.contains(value); }
  private static boolean manual(Schedule schedule) { return "UNKNOWN".equals(schedule.parentStatus()); }

  private static Identity identity(Authentication authentication) {
    if (authentication == null || authentication instanceof AnonymousAuthenticationToken || !authentication.isAuthenticated()
        || authentication.getName() == null || authentication.getName().isBlank()) throw invalidIdentity();
    Long tenant = exactTenant(authentication.getDetails());
    if (tenant == null || tenant <= 0 || !tenant.equals(TenantContext.get())) throw invalidIdentity();
    return new Identity(tenant, authentication.getName());
  }

  private static Long exactTenant(Object details) {
    try {
      if (details instanceof Byte || details instanceof Short || details instanceof Integer || details instanceof Long)
        return ((Number) details).longValue();
      if (details instanceof BigInteger n) return n.longValueExact();
      if (details instanceof BigDecimal n) return n.longValueExact();
      if (details instanceof Double || details instanceof Float) {
        double n = ((Number) details).doubleValue();
        return Double.isFinite(n) ? BigDecimal.valueOf(n).longValueExact() : null;
      }
      return null;
    } catch (ArithmeticException ignored) { return null; }
  }

  private static AuthenticationCredentialsNotFoundException invalidIdentity() {
    return new AuthenticationCredentialsNotFoundException("Invalid authentication context");
  }

  private static Map<String, String> parameters(Request request, Set<String> allowed) {
    Map<String, String> result = new HashMap<>();
    for (QueryParameter parameter : request.query()) {
      if (parameter == null || !contains(allowed, parameter.name())) throw error(UNKNOWN_PARAMETER);
      if (result.containsKey(parameter.name())) throw error(DUPLICATE_PARAMETER);
      result.put(parameter.name(), parameter.value());
    }
    if (request.bodyNonEmpty()) throw error(BODY_NOT_ALLOWED);
    if (nonEmpty(request.gameHeaders()) || nonEmpty(request.environmentHeaders()) || nonEmpty(request.zoneHeaders()))
      throw error(UNSUPPORTED_SCOPE_HEADER);
    return result;
  }

  private static boolean nonEmpty(List<String> headers) {
    return headers.stream().anyMatch(value -> value != null && !value.isEmpty());
  }

  private static Filters filters(Map<String, String> values) {
    long after = values.containsKey("afterId") ? positiveDecimal(values.get("afterId"), INVALID_AFTER_ID) : 0;
    long limit = values.containsKey("limit") ? positiveDecimal(values.get("limit"), INVALID_LIMIT) : 20;
    if (limit > 100) throw error(INVALID_LIMIT);
    Long run = values.containsKey("runId") ? positiveDecimal(values.get("runId"), INVALID_RUN_ID) : null;
    String requested = values.get("requestedBy");
    if (values.containsKey("requestedBy") && (requested == null || requested.isBlank() || requested.length() > 100
        || !requested.equals(requested.strip()) || boundarySpace(requested)
        || requested.codePoints().anyMatch(Character::isISOControl)))
      throw error(INVALID_REQUESTED_BY);
    return new Filters(after, (int) limit, requested, run);
  }

  private static boolean boundarySpace(String value) {
    return !value.isEmpty() && (Character.isSpaceChar(value.codePointAt(0))
        || Character.isSpaceChar(value.codePointBefore(value.length())));
  }

  private static long positiveDecimal(String value, ReadReason reason) {
    if (value == null || !value.matches("[1-9][0-9]*")) throw error(reason);
    try { return Long.parseLong(value); } catch (NumberFormatException ignored) { throw error(reason); }
  }

  private static LegacyExportApprovalReadException error(ReadReason reason) {
    return LegacyExportApprovalReadException.of(reason);
  }
}
