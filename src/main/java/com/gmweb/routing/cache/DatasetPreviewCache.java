package com.gmweb.routing.cache;

import com.gmweb.datasource.DataAccessService;
import com.gmweb.datasource.SourceReadFailure;
import com.gmweb.datasource.DataContract.Filter;
import com.gmweb.datasource.DataContract.ReadResult;
import com.gmweb.datasource.DataContract.ReadOrigin;
import com.gmweb.datasource.DataContract.ReadReceipt;
import com.gmweb.routing.DatasetFieldAccess;
import com.gmweb.routing.DatasetQueryPlanner;
import com.gmweb.routing.DatasetResultMapper;
import com.gmweb.routing.RoutingContract.PreviewRequest;
import com.gmweb.routing.cache.PreviewCacheComputation.RequestFrame;
import com.gmweb.routing.cache.PreviewCacheCoordinator.AwaitOutcome;
import com.gmweb.routing.cache.PreviewCacheCoordinator.Registration;
import com.gmweb.routing.cache.PreviewCacheCoordinator.Slot;
import com.gmweb.security.TenantContext;
import com.gmweb.service.FieldPolicyService;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionalEventListener;

/** Bounded, process-local cache for ordinary ad hoc dataset previews. */
@Component
@ConditionalOnProperty(name = "app.data-platform.preview-cache.enabled", havingValue = "true")
public final class DatasetPreviewCache {
  private static final Logger log = LoggerFactory.getLogger(DatasetPreviewCache.class);

  private final PreviewCacheComputation computation;
  private final PreviewCacheReuseGuard reuse;
  private final PreviewCacheCoordinator coordinator;

  @Autowired
  public DatasetPreviewCache(DatasetQueryPlanner planner, DataAccessService access,
      FieldPolicyService policies, DatasetFieldAccess fields) {
    this(new PreviewCacheComputation(planner, access, new DatasetResultMapper(policies, fields), fields, policies),
        new PreviewCacheReuseGuard(planner, fields, policies),
        new PreviewCacheCoordinator(PreviewCacheCoordinator.Settings.defaults()));
  }

  DatasetPreviewCache(PreviewCacheComputation computation, PreviewCacheReuseGuard reuse,
      PreviewCacheCoordinator coordinator) {
    this.computation = computation;
    this.reuse = reuse;
    this.coordinator = coordinator;
  }

  @TransactionalEventListener(fallbackExecution = true)
  public void invalidateAfterChange(PreviewCacheDependenciesChanged change) {
    coordinator.invalidateAll(change.tenantId());
  }

  /** An empty result leaves the caller on the original preview path. */
  public Optional<ReadResult> readIfEligible(long datasetId, PreviewRequest request, String actor, boolean refresh) {
    if (!supported(request)) return Optional.empty();
    Scope scope = Scope.current(actor);
    if (scope == null) return Optional.empty();

    RequestFrame frame = computation.begin(datasetId, request, scope.subject());
    scope.requireCurrent();
    // Alias membership and mappings can change at the source without a platform version change.
    // Every Elasticsearch preview must check the current mapping before returning rows.
    if (frame.directSource()) {
      var result = computation.completeDirect(frame);
      scope.requireCurrent();
      return Optional.of(result);
    }
    PreviewCacheKey key = PreviewCacheKey.canonical(scope.tenant(), scope.subject(), frame.planA(),
        frame.request(), frame.snapshotA());
    PreviewCachePublication hit = refresh ? null : coordinator.lookup(scope.tenant(), key);
    if (hit != null) {
      var checked = reuse.review(scope.tenant(), scope.subject(), frame, hit);
      scope.requireCurrent();
      log.debug("PREVIEW_CACHE_HIT");
      return Optional.of(checked.toResponse().withReceipt(new ReadReceipt(hit.fetchedAt(), ReadOrigin.CACHE, false, false)));
    }

    Registration registration = refresh ? coordinator.startRefresh(scope.tenant(), key)
        : coordinator.registerOrJoin(scope.tenant(), key);
    return Optional.of(switch (registration.role()) {
      case LEADER -> readLeader(scope, frame, registration.slot());
      case WAITER -> awaitLeader(scope, frame, registration);
      case BYPASS_CAPACITY -> {
        var outcome = computation.complete(frame);
        scope.requireCurrent();
        yield fresh(outcome);
      }
    });
  }

  private ReadResult readLeader(Scope scope, RequestFrame frame, Slot slot) {
    try {
      var outcome = computation.complete(frame);
      scope.requireCurrent();
      coordinator.decideSuccess(slot, PreviewCachePublication.fromOutcome(scope.tenant(), scope.subject(), outcome));
      return fresh(outcome);
    } catch (RuntimeException | Error failure) {
      coordinator.decideFailure(slot, failure);
      throw failure;
    } finally {
      coordinator.finallyRelease(slot);
    }
  }

  private ReadResult awaitLeader(Scope scope, RequestFrame frame, Registration registration) {
    var slot = registration.slot();
    var token = registration.token();
    try {
      AwaitOutcome decision = coordinator.awaitDecision(slot, token);
      if (decision.kind() != PreviewCacheCoordinator.AwaitKind.SUCCESS_CANDIDATE) {
        throw waiterFailure(decision);
      }
      scope.requireCurrent();
      var checked = reuse.review(scope.tenant(), scope.subject(), frame, decision.publication());
      scope.requireCurrent();
      switch (coordinator.commitDelivery(slot, token)) {
        case COMMITTED:
          log.debug("PREVIEW_CACHE_SHARED");
          return checked.toResponse().withReceipt(
              new ReadReceipt(decision.publication().fetchedAt(), ReadOrigin.SHARED, false, false));
        case REJECTED_CANCELLED:
          throw new IllegalStateException("等待共享预览已取消");
        case REJECTED_TIMED_OUT:
          throw new SourceReadFailure(SourceReadFailure.Reason.TIMEOUT);
        default:
          throw new IllegalStateException("无法交付共享预览");
      }
    } finally {
      coordinator.releaseWaiter(slot, token);
    }
  }

  private static ReadResult fresh(PreviewCacheComputation.Outcome outcome) {
    return outcome.response().withReceipt(new ReadReceipt(outcome.fetchedAt(), ReadOrigin.SOURCE, false, false));
  }

  private static RuntimeException waiterFailure(AwaitOutcome decision) {
    if (decision.cause() instanceof RuntimeException failure) return failure;
    if (decision.cause() instanceof Error failure) throw failure;
    if (decision.kind() == PreviewCacheCoordinator.AwaitKind.TIMED_OUT)
      return new SourceReadFailure(SourceReadFailure.Reason.TIMEOUT);
    return new IllegalStateException(switch (decision.kind()) {
      case CANCELLED -> "等待共享预览已取消";
      case INTERRUPTED -> "等待共享预览已中断";
      default -> "无法交付共享预览";
    });
  }

  private static boolean supported(PreviewRequest request) {
    return request != null && request.aggregation() == null && request.limit() > 0
        && request.context() != null && request.fields() != null
        && request.fields().stream().noneMatch(Objects::isNull)
        && request.sort() != null && request.sort().stream().allMatch(sort -> sort != null && sort.field() != null)
        && request.filters() != null && request.filters().stream().allMatch(DatasetPreviewCache::supported)
        && (request.filterGroup() == null || request.filterGroup().leaves().stream().allMatch(DatasetPreviewCache::supported));
  }

  private static boolean supported(Filter filter) {
    if (filter == null || filter.field() == null || filter.operator() == null || filter.relativeTime() != null) return false;
    return switch (filter.operator()) {
      case IS_NULL, NOT_NULL -> true;
      case IN_RELATIVE_TIME -> false;
      case IN -> filter.value() instanceof List<?> candidates
          && candidates.stream().allMatch(DatasetPreviewCache::supportedScalar);
      default -> supportedScalar(filter.value());
    };
  }

  private static boolean supportedScalar(Object value) {
    return value instanceof String || value instanceof Boolean
        || value instanceof Number number && PreviewCacheComputation.isImmutableNumber(number);
  }

  private record Scope(long tenant, String subject) {
    private static Scope current(String actor) {
      Long tenant = TenantContext.get();
      var authentication = SecurityContextHolder.getContext().getAuthentication();
      if (tenant == null || tenant <= 0 || authentication == null || !authentication.isAuthenticated()
          || authentication instanceof AnonymousAuthenticationToken || !tenant.equals(authentication.getDetails())) {
        return null;
      }
      String subject = authentication.getName();
      return subject != null && !subject.isBlank() && subject.equals(actor) && subject.equals(TenantContext.actor())
          ? new Scope(tenant, subject) : null;
    }

    private void requireCurrent() {
      if (!equals(current(subject))) throw new AccessDeniedException("预览身份已变化");
    }
  }
}
