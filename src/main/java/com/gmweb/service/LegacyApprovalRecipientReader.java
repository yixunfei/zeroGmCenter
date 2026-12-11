package com.gmweb.service;

import static com.gmweb.service.LegacyApprovalRecipients.Group.*;
import static com.gmweb.service.LegacyApprovalRecipients.Status.*;

import com.gmweb.identity.store.BusinessUserIdentityReader;
import com.gmweb.identity.store.BusinessUserIdentityReader.Dialect;
import com.gmweb.model.User;
import com.gmweb.repo.LegacyExportApprovalReadStore;
import com.gmweb.repo.TenantRepository;
import com.gmweb.repo.UserRepository;
import com.gmweb.security.AuthorizationService;
import com.gmweb.security.BackgroundExecutionContext;
import com.gmweb.service.LegacyApprovalEvent.Entry;
import com.gmweb.service.LegacyApprovalRecipients.Group;
import com.gmweb.service.LegacyApprovalRecipients.Reference;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/** One fresh snapshot for anchors, user identity and current legacy READ permission facts. */
@Service
public class LegacyApprovalRecipientReader {
  /** A reader-created binding, not proof of a committed event or of the caller's identity. */
  static final class AuthorizedReference {
    private final Reference reference;
    private final long tenantId, userId;
    private final String businessIncarnation;

    private AuthorizedReference(Reference reference, long tenantId, long userId, String incarnation) {
      this.reference = reference; this.tenantId = tenantId; this.userId = userId;
      this.businessIncarnation = incarnation;
    }
    Reference reference() { return reference; }
    long tenantId() { return tenantId; }
    long userId() { return userId; }
    String businessIncarnation() { return businessIncarnation; }
    @Override public String toString() { return "AuthorizedReference"; }
  }

  /** Immutable permission result owned by this reader, not a delivery or committed-event credential. */
  public static final class RoutePreparation {
    private final UnauthorisedApprovalRoute.Snapshot routeSnapshot;
    private final LegacyApprovalRecipients recipients;
    private final List<AuthorizedReference> authorizedReferences;

    private RoutePreparation(UnauthorisedApprovalRoute.Snapshot snapshot, LegacyApprovalRecipients recipients,
        List<AuthorizedReference> authorizedReferences) {
      this.routeSnapshot = snapshot; this.recipients = recipients;
      this.authorizedReferences = List.copyOf(authorizedReferences);
    }

    /** Null when no trustworthy snapshot can be returned, e.g. an invalid anchor or a failure before capture. */
    public UnauthorisedApprovalRoute.Snapshot routeSnapshot() { return routeSnapshot; }
    public LegacyApprovalRecipients recipients() { return recipients; }
    public LegacyApprovalRecipients.Status status() { return recipients.status(); }
    List<AuthorizedReference> authorizedReferences() { return authorizedReferences; }

    private static RoutePreparation captured(UnauthorisedApprovalRoute.Snapshot snapshot,
        LegacyApprovalRecipients recipients, List<AuthorizedReference> authorized) {
      if (snapshot == null || recipients.observation() == null
          || recipients.observation().tenantId() != snapshot.tenantId()
          || !java.util.Objects.equals(recipients.revision(), snapshot.revision())
          || !java.util.Objects.equals(recipients.contentVersion(), snapshot.contentVersion())
          || recipients.globalEnabled() != snapshot.globalEnabled()
          || recipients.tenantEnabled() != snapshot.tenantEnabled()
          || recipients.references().stream().anyMatch(r -> snapshot.bindings().stream().noneMatch(b -> b == r.binding()))
          || authorized.size() != recipients.references().size()
          || (recipients.status() != ELIGIBLE && !authorized.isEmpty()))
        return closed(PREPARE_FAILED);
      Set<Long> seen = new HashSet<>();
      for (int i = 0; i < authorized.size(); i++) {
        AuthorizedReference a = authorized.get(i);
        Reference r = recipients.references().get(i);
        if (a == null || a.reference != r || a.tenantId != snapshot.tenantId() || a.tenantId != r.tenantId()
            || a.userId != r.userId() || !seen.add(a.userId) || !BusinessUserIdentityReader.valid(a.businessIncarnation))
          return closed(PREPARE_FAILED);
      }
      return new RoutePreparation(snapshot, recipients, authorized);
    }

    static RoutePreparation closed(LegacyApprovalRecipients.Status status) {
      return new RoutePreparation(null, LegacyApprovalRecipients.closed(status), List.of());
    }

    @Override public String toString() { return "LegacyApprovalRoutePreparation"; }
  }

  /** Carries only our immutable failed preparation across the transaction rollback boundary. */
  static final class PreparationFailure extends RuntimeException {
    private final RoutePreparation result;
    private PreparationFailure(RoutePreparation result) {
      super("PREPARE_FAILED", null, false, false); this.result = result;
    }
    RoutePreparation result() { return result; }
    @Override public String toString() { return "PreparationFailure[PREPARE_FAILED]"; }
  }

  private final LegacyApprovalObservationReader observations;
  private final LegacyExportApprovalReadStore reads;
  private final TenantApprovalRouteRegistry routes;
  private final TenantRepository tenants;
  private final UserRepository users;
  private final AuthorizationService authorization;
  private final BusinessUserIdentityReader identities;

  public LegacyApprovalRecipientReader(LegacyApprovalObservationReader observations,
      LegacyExportApprovalReadStore reads, TenantApprovalRouteRegistry routes, TenantRepository tenants,
      UserRepository users, AuthorizationService authorization, BusinessUserIdentityReader identities) {
    this.observations = observations; this.reads = reads; this.routes = routes;
    this.tenants = tenants; this.users = users; this.authorization = authorization; this.identities = identities;
  }

  @Transactional(propagation = Propagation.REQUIRES_NEW, readOnly = true, isolation = Isolation.REPEATABLE_READ)
  public LegacyApprovalRecipients prepare(LegacyApprovalObservationResult previous) {
    return calculate(previous, false, null).recipients();
  }

  Dialect configuredDialect() { return identities.configuredDialect(); }

  /** Package-local entry: only the suspended resolver calls this through the Spring proxy. */
  @Transactional(propagation = Propagation.REQUIRES_NEW, readOnly = true, isolation = Isolation.REPEATABLE_READ)
  RoutePreparation prepareRoute(LegacyApprovalObservationResult previous) {
    return prepareCaptured(previous, Dialect.MYSQL);
  }

  @Transactional(propagation = Propagation.REQUIRES_NEW, readOnly = true, isolation = Isolation.SERIALIZABLE)
  RoutePreparation prepareRouteH2(LegacyApprovalObservationResult previous) {
    return prepareCaptured(previous, Dialect.H2);
  }

  private RoutePreparation prepareCaptured(LegacyApprovalObservationResult previous, Dialect dialect) {
    identities.verifySnapshot(dialect);
    Calculation result = calculate(previous, true, dialect);
    return result.snapshot() == null ? RoutePreparation.closed(result.recipients().status())
        : RoutePreparation.captured(result.snapshot(), result.recipients(), result.authorized());
  }

  private record Calculation(UnauthorisedApprovalRoute.Snapshot snapshot, LegacyApprovalRecipients recipients,
      List<AuthorizedReference> authorized) {}

  private Calculation calculate(LegacyApprovalObservationResult previous, boolean preserveOrigin, Dialect dialect) {
    var checked = observations.revalidate(previous);
    if (checked.observation() == null) return closed(
        checked.skip() == LegacyApprovalObservationResult.Skip.ANCHOR_INVALID ? ANCHOR_INVALID : PRECONDITION_NOT_MET);
    var observation = checked.observation();
    long tenant = observation.tenantId();
    var snapshot = routes.current(tenant);
    if (preserveOrigin) {
      if (!knownSnapshot(tenant, snapshot)) return closed(PREPARE_FAILED);
      if (snapshot.error() == UnauthorisedApprovalRoute.Error.LOAD_FAILED)
        return result(PREPARE_FAILED, observation, snapshot, List.of(), List.of());
    }
    try {
      return calculateRecipients(observation, snapshot, preserveOrigin, dialect);
    } catch (RuntimeException failure) {
      if (!preserveOrigin) throw failure;
      Calculation failed = result(PREPARE_FAILED, observation, snapshot, List.of(), List.of());
      throw new PreparationFailure(RoutePreparation.captured(snapshot, failed.recipients(), failed.authorized()));
    }
  }

  private Calculation calculateRecipients(LegacyApprovalObservation observation,
      UnauthorisedApprovalRoute.Snapshot snapshot, boolean captureIdentity, Dialect dialect) {
    long tenant = observation.tenantId();
    switch (snapshot.status()) {
      case DISABLED: return result(DISABLED, observation, snapshot, List.of(), List.of());
      case NO_ROUTE: return result(NO_ROUTE, observation, snapshot, List.of(), List.of());
      case ROUTE_INVALID: return result(ROUTE_INVALID, observation, snapshot, List.of(), List.of());
      case CANDIDATES: break;
    }
    if (snapshot.bindings().size() > 100 || snapshot.bindings().stream().anyMatch(b -> b.tenantId() != tenant))
      return result(ROUTE_INVALID, observation, snapshot, List.of(), List.of());
    if (tenants.findById(tenant).filter(t -> t.acceptsRequests()).isEmpty())
      return result(NO_RECIPIENT, observation, snapshot, List.of(), List.of());
    String requestedBy = switch (observation.eventKind()) {
      case APPROVAL_PENDING, APPROVAL_DECIDED, APPROVAL_EXPIRED, MANUAL_RESOLVED ->
          reads.detail(tenant, observation.exportId())
              .orElseThrow(() -> new IllegalStateException("missing child")).requestedBy();
      case PARENT_UNKNOWN, LATE_CHILD_TERMINAL -> null;
    };
    List<Reference> eligible = new ArrayList<>();
    List<AuthorizedReference> authorized = new ArrayList<>();
    Set<Long> seen = new HashSet<>();
    boolean verifiedTables = false;
    for (var binding : snapshot.bindings()) {
      if (captureIdentity && !seen.add(binding.userId())) throw new IllegalStateException("Duplicate recipient");
      User user = users.findByTenantIdAndId(tenant, binding.userId()).orElse(null);
      if (user == null || !user.isEnabled() || user.getUsername() == null || user.getUsername().isBlank()
          || (user.getLockedUntil() != null && user.getLockedUntil().isAfter(LocalDateTime.now()))) continue;
      try (var ignored = new BackgroundExecutionContext(tenant, null, null, user.getUsername())) {
        var auth = SecurityContextHolder.getContext().getAuthentication();
        Set<Group> groups = groups(observation, requestedBy, user.getUsername(), auth, captureIdentity, tenant, binding.userId());
        if (!groups.isEmpty()) {
          Entry entry = observation.exportId() == null ? Entry.HISTORY
              : groups.contains(REQUESTER) || groups.contains(APPROVER) ? Entry.ITEM : Entry.RUN_APPROVAL;
          Reference reference = new Reference(tenant, binding.userId(), binding, groups, entry);
          if (captureIdentity) {
            if (!verifiedTables) { identities.verifyTables(dialect); verifiedTables = true; }
            String incarnation = identities.readEligible(dialect, tenant, binding.userId());
            authorized.add(bind(observation, snapshot, binding, user, reference, incarnation));
          }
          eligible.add(reference);
        }
      }
    }
    return result(eligible.isEmpty() ? NO_RECIPIENT : ELIGIBLE, observation, snapshot, eligible, authorized);
  }

  private static AuthorizedReference bind(LegacyApprovalObservation observation, UnauthorisedApprovalRoute.Snapshot snapshot,
      UnauthorisedApprovalRoute.Binding binding, User user, Reference reference, String incarnation) {
    long tenant = observation.tenantId(), userId = binding.userId();
    if (snapshot.tenantId() != tenant || binding.tenantId() != tenant || reference.binding() != binding
        || snapshot.bindings().stream().noneMatch(b -> b == binding) || reference.tenantId() != tenant
        || reference.userId() != userId || !Objects.equals(user.getTenantId(), tenant)
        || !Objects.equals(user.getId(), userId) || !BusinessUserIdentityReader.valid(incarnation))
      throw new IllegalStateException("Recipient binding failed");
    return new AuthorizedReference(reference, tenant, userId, incarnation);
  }

  private Set<Group> groups(LegacyApprovalObservation o, String requestedBy, String username,
      org.springframework.security.core.Authentication auth, boolean captureIdentity, long tenant, long userId) {
    EnumSet<Group> groups = EnumSet.noneOf(Group.class);
    boolean requester = switch (o.eventKind()) {
      case APPROVAL_PENDING, APPROVAL_DECIDED, APPROVAL_EXPIRED, MANUAL_RESOLVED -> true;
      default -> false;
    };
    boolean operations = switch (o.eventKind()) {
      case APPROVAL_DECIDED, APPROVAL_EXPIRED, PARENT_UNKNOWN, LATE_CHILD_TERMINAL, MANUAL_RESOLVED -> true;
      default -> false;
    };
    if (requester && username.equals(requestedBy) && has(auth, "export:request", captureIdentity, tenant, userId)) groups.add(REQUESTER);
    if (o.eventKind() == LegacyApprovalEvent.Kind.APPROVAL_PENDING
        && Set.of(LegacyApprovalEvent.Approval.PENDING, LegacyApprovalEvent.Approval.APPROVED,
            LegacyApprovalEvent.Approval.REJECTED, LegacyApprovalEvent.Approval.EXPIRED).contains(o.approvalState())
        && has(auth, "export:approve", captureIdentity, tenant, userId)) groups.add(APPROVER);
    if (operations && has(auth, "config:read", captureIdentity, tenant, userId)) groups.add(OPERATIONS);
    return groups;
  }

  private boolean has(org.springframework.security.core.Authentication auth, String permission,
      boolean captureIdentity, long tenant, long userId) {
    return captureIdentity ? authorization.hasForRecipient(auth, permission, tenant, userId)
        : authorization.has(auth, permission);
  }

  /** Reject inconsistent provenance before it can be interpreted as a valid route or an invalid configuration. */
  private static boolean knownSnapshot(long tenant, UnauthorisedApprovalRoute.Snapshot s) {
    if (s == null || s.tenantId() != tenant || s.status() == null || s.error() == null) return false;
    if (s.error() != UnauthorisedApprovalRoute.Error.NONE) {
      boolean knownError = switch (s.error()) {
        case LOAD_FAILED, INPUT_BUDGET, INPUT_INVALID, TOP_LEVEL_INVALID, TENANT_LIMIT,
            TENANT_INVALID, USER_LIMIT, REVISION_REUSED, REVISION_LIMIT -> true;
        default -> false;
      };
      return knownError && s.status() == UnauthorisedApprovalRoute.Status.ROUTE_INVALID && !s.tenantEnabled()
          && s.revision() == null && s.contentVersion() == null && s.bindings().isEmpty();
    }
    if (s.status() == UnauthorisedApprovalRoute.Status.ROUTE_INVALID) return false;
    boolean versioned = s.revision() != null && !s.revision().isBlank()
        && s.contentVersion() != null && !s.contentVersion().isBlank();
    boolean unversioned = s.revision() == null && s.contentVersion() == null;
    if (!versioned && !unversioned) return false;
    return switch (s.status()) {
      case DISABLED -> (!s.globalEnabled() || !s.tenantEnabled()) && s.bindings().isEmpty()
          && (versioned || (!s.globalEnabled() && !s.tenantEnabled() && unversioned));
      case NO_ROUTE -> s.globalEnabled() && s.bindings().isEmpty()
          && (s.tenantEnabled() ? versioned : unversioned);
      case CANDIDATES -> s.globalEnabled() && s.tenantEnabled() && versioned && !s.bindings().isEmpty()
          && s.bindings().stream().allMatch(b -> b.tenantId() == tenant && b.userId() > 0
              && b.targetRef() != null && !b.targetRef().isBlank() && b.channel() != null);
      case ROUTE_INVALID -> false;
    };
  }

  private static Calculation result(LegacyApprovalRecipients.Status status, LegacyApprovalObservation o,
      UnauthorisedApprovalRoute.Snapshot snapshot, List<Reference> references, List<AuthorizedReference> authorized) {
    return new Calculation(snapshot,
        new LegacyApprovalRecipients(status, o, snapshot.revision(), snapshot.contentVersion(),
            snapshot.globalEnabled(), snapshot.tenantEnabled(), references), List.copyOf(authorized));
  }

  private static Calculation closed(LegacyApprovalRecipients.Status status) {
    return new Calculation(null, LegacyApprovalRecipients.closed(status), List.of());
  }
}
