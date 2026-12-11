package com.gmweb.datasource.http;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.gmweb.datasource.ConnectionFailure;
import com.gmweb.datasource.ConnectionSettings;
import com.gmweb.datasource.ConnectorSessions.Lease;
import com.gmweb.datasource.ConnectorType;
import com.gmweb.datasource.DataConnectionService;
import com.gmweb.datasource.DataContract.Field;
import com.gmweb.datasource.DataContract.HttpOffsetPagination;
import com.gmweb.datasource.DataContract.HttpPagination;
import com.gmweb.datasource.DataContract.ReadRequest;
import com.gmweb.datasource.DataContract.ValueType;
import com.gmweb.model.RemoteConnection;
import com.gmweb.queryexecution.DatasetStreamFactory;
import com.gmweb.queryexecution.ExecutionPermits;
import com.gmweb.queryexecution.QuerySessions;
import com.gmweb.remote.RemoteHttpClient;
import com.gmweb.repo.RemoteConnectionRepository;
import com.gmweb.routing.DatasetQueryPlanner;
import com.gmweb.routing.DatasetResultMapper;
import com.gmweb.routing.cache.PreviewCachePolicySnapshot.FieldDecisionPair;
import com.gmweb.service.FieldPolicyService.Decision;
import com.gmweb.routing.RoutingContract.BindingView;
import com.gmweb.routing.RoutingContract.Context;
import com.gmweb.routing.RoutingContract.DatasetView;
import com.gmweb.routing.RoutingContract.Distribution;
import com.gmweb.routing.RoutingContract.ExecutionStamp;
import com.gmweb.routing.RoutingContract.PreviewPlan;
import com.gmweb.routing.RoutingContract.PreviewRequest;
import com.gmweb.security.TenantContext;
import com.gmweb.service.AuditService;
import com.gmweb.service.SecretProvider;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import java.util.function.Supplier;
import org.junit.jupiter.api.Test;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.reactive.function.client.WebClient;

/**
 * H03-GATE-REPAIR / D02 acceptance for the retry path of the HTTP page/pageSize cursor, executed
 * through the real factory, stream and {@link QuerySessions} chain over the isolated local
 * {@link MockPageApi} (no real endpoint).
 *
 * <p>Core invariant (H03-POLICY-01): every actual HTTP request — the first send of a page AND
 * every bounded retry after 429/5xx — re-runs the complete execution-policy review (caller guard,
 * live planner execution stamp, field-policy fingerprint, connection-enabled) before its
 * subscription. A live change observed during the backoff must stop the retry, fail the session,
 * and release the lease and the execution permit exactly once through the real owner chain
 * (the QuerySessions exception path), with no manual close and no further page request.
 *
 * <p>The live changes are independent state switches flipped only after the first page-2 request
 * has been observed on the wire; they never masquerade as "the Nth guard call throws".
 */
class HttpPaginationRetryGuardTest {
  private static final HttpPagination PROTOCOL = new HttpPagination(
      "data.items", "data.has_next", "data.page", "page", "page_size",
      100, 10000, 1000000, 100000000, 600000);
  private static final HttpOffsetPagination OFFSET_PROTOCOL = new HttpOffsetPagination(
      "data.items", "data.has_next", "data.offset", "offset", "limit",
      100, 10000, 1000000, 100000000, 600000);
  private static final long TENANT = 7L;
  private static final long CONNECTION_ID = 5L;

  /** V01 review counterexample, kept as a maintainable regression: fingerprint flips mid-backoff. */
  @Test
  void fieldPolicyFingerprintChangeDuring429BackoffPreventsTheRetryAndAutoReleases() throws Exception {
    policyChangeDuring429BackoffMustPreventRetry(fixture -> fixture.tightenPolicy.set(true));
  }

  /** Same boundary with the other half of the review: the live planner execution stamp changes. */
  @Test
  void executionStampChangeDuring429BackoffPreventsTheRetryAndAutoReleases() throws Exception {
    policyChangeDuring429BackoffMustPreventRetry(fixture -> fixture.changeStamp.set(true));
  }

  /**
   * H03-HTTP-OFFSET R30: the same mid-backoff revocation over the offset/limit protocol — the
   * policy flip observed while the reader sits in the window-2 Retry-After backoff must stop the
   * retry, fail the session and auto-release everything, exactly like the page twin.
   */
  @Test
  void fieldPolicyChangeDuring429BackoffOnTheOffsetProtocolPreventsTheRetryAndAutoReleases() throws Exception {
    try (MockOffsetApi api = new MockOffsetApi(script -> {
      script.totalRows = 425;
      script.limit = 100;
      script.rateLimitOnOffset = 100; // window 2 is answered 429 once
      script.rateLimitTimes = 1;
      script.retryAfter = "1"; // parks the reader in the backoff long enough to flip live state
    })) {
      Fixture fixture = new Fixture(api);
      QuerySessions sessions = new QuerySessions(fixture.factory, mock(AuditService.class));
      ExecutorService executor = Executors.newSingleThreadExecutor();
      try {
        Future<Throwable> read = executor.submit(() -> {
          try {
            runAsCall(() -> sessions.open(1, request(200), null, () -> {}));
            return null;
          } catch (Throwable failure) {
            return failure;
          }
        });
        waitUntilOffsetRequested(api, 100);
        assertThat(api.requestsForOffset(100)).as("first window-2 request observed").isEqualTo(1);
        fixture.tightenPolicy.set(true); // the live policy store changes during the backoff
        assertThat(read.get(10, TimeUnit.SECONDS)).isInstanceOf(ConnectionFailure.class);
        assertThat(fixture.released.get()).as("execution permit released once").isEqualTo(1);
        verify(fixture.lease, times(1)).close();
        assertThat(api.requestsForOffset(200)).as("no window after the revoked one").isZero();
        assertThat(api.requestsForOffset(100)).as("revoked window must not be retried").isEqualTo(1);
      } finally {
        sessions.shutdown();
        executor.shutdownNow();
        assertThat(executor.awaitTermination(5, TimeUnit.SECONDS)).isTrue();
      }
    }
  }

  /**
   * The real owner close chain: {@code QuerySessions.close(token)} → stream → cursor must end an
   * in-flight page, free the blocked reader, publish nothing more, and release lease and permit
   * exactly once. Resource assertions run before any test-side cleanup. The reader's outcome is
   * recorded explicitly — the close-first terminal state is a failure with NO new {@link
   * QuerySessions.Page} returned — so "nothing was published" is proven by the captured result,
   * not merely by the thread exiting.
   */
  @Test
  void querySessionsCloseTerminatesAnInFlightPageAndReleasesEverythingExactlyOnce() throws Exception {
    try (MockPageApi api = new MockPageApi(script -> {
      script.delayOnPage = 3;
      script.delayOnPageMs = 5_000; // page 3 is parked far beyond every bounded wait below
      script.delayRelease = new java.util.concurrent.CountDownLatch(1);
    })) {
      Fixture fixture = new Fixture(api);
      QuerySessions sessions = new QuerySessions(fixture.factory, mock(AuditService.class));
      ExecutorService executor = Executors.newFixedThreadPool(2);
      try {
        // Batch size 100: open completes after pages 1–2 (page 2 is fast) and holds one pending
        // lookahead row; the reader's next batch parks on the in-flight page-3 request.
        String token = executor.submit(() -> runAsCall(() ->
                sessions.open(1, request(100), null, () -> {}).cursor()))
            .get(10, TimeUnit.SECONDS);
        Future<NextOutcome> reading = executor.submit(() -> runAsCall(() -> {
          try {
            return new NextOutcome(sessions.next(token, 1), null);
          } catch (Throwable failure) {
            return new NextOutcome(null, failure);
          }
        }));
        waitUntilPageRequested(api, 3);
        assertThat(api.requestsForPage(3)).isEqualTo(1); // the reader is parked on page 3
        executor.submit(() -> runAs(() -> sessions.close(token))).get(5, TimeUnit.SECONDS);
        NextOutcome outcome = reading.get(2, TimeUnit.SECONDS);
        assertThat(outcome.failure())
            .as("the owner close chain freed the blocked reader with a cancellation failure")
            .isInstanceOf(ConnectionFailure.class);
        assertThat(outcome.page())
            .as("close completed first: no new Page may be returned to the reader")
            .isNull();
        assertThat(api.requestsForPage(4)).as("nothing is requested after close").isZero();
        assertThatThrownBy(() -> runAs(() -> sessions.next(token, 2)))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("查询会话已关闭或过期");
        // resource assertions BEFORE any test-side cleanup runs
        assertThat(fixture.released.get()).as("execution permit released once").isEqualTo(1);
        verify(fixture.lease, times(1)).close();
      } finally {
        sessions.shutdown();
        executor.shutdownNow();
        assertThat(executor.awaitTermination(5, TimeUnit.SECONDS)).isTrue();
        api.releaseDelayedResponses();
        api.awaitQuiesce(5_000);
      }
    }
  }

  /** Explicit reader outcome: either the returned Page or the recorded failure, never swallowed. */
  private record NextOutcome(QuerySessions.Page page, Throwable failure) {}

  /**
   * Shared timing for both policy variants: the reader (via {@code sessions.open}) passes the
   * batch-front review, its page-2 request is answered 429 once, and the live state flips while
   * the reader sits in the Retry-After backoff. The retry must never leave; the session fails and
   * the owner chain auto-releases everything before any manual cleanup.
   */
  private void policyChangeDuring429BackoffMustPreventRetry(Consumer<Fixture> change) throws Exception {
    try (MockPageApi api = new MockPageApi(script -> {
      script.rateLimitOnPage = 2;
      script.rateLimitTimes = 1;
      script.retryAfter = "1"; // parks the reader in the backoff long enough to flip live state
    })) {
      Fixture fixture = new Fixture(api);
      QuerySessions sessions = new QuerySessions(fixture.factory, mock(AuditService.class));
      ExecutorService executor = Executors.newSingleThreadExecutor();
      try {
        Future<Throwable> read = executor.submit(() -> {
          try {
            runAsCall(() -> sessions.open(1, request(200), null, () -> {}));
            return null;
          } catch (Throwable failure) {
            return failure;
          }
        });
        waitUntilPageRequested(api, 2);
        assertThat(api.requestsForPage(2)).as("first page-2 request observed").isEqualTo(1);
        change.accept(fixture); // independent live state, flipped only after that observation
        assertThat(read.get(10, TimeUnit.SECONDS)).isInstanceOf(ConnectionFailure.class);
        // The QuerySessions exception path is the real owner: everything is already released
        // before any test-side shutdown or manual close runs.
        assertThat(fixture.released.get()).as("execution permit released once").isEqualTo(1);
        verify(fixture.lease, times(1)).close();
        assertThat(api.requestsForPage(3)).as("no page after the revoked one").isZero();
        assertThat(api.requestsForPage(2)).as("revoked page must not be retried").isEqualTo(1);
      } finally {
        sessions.shutdown();
        executor.shutdownNow();
        assertThat(executor.awaitTermination(5, TimeUnit.SECONDS)).isTrue();
      }
    }
  }

  /** Mocked execution layer over a real HTTP session; two independent live-state switches. */
  private static final class Fixture {
    final AtomicBoolean tightenPolicy = new AtomicBoolean();
    final AtomicBoolean changeStamp = new AtomicBoolean();
    final AtomicInteger released = new AtomicInteger();
    final Lease lease = mock(Lease.class);
    final DatasetStreamFactory factory;

    Fixture(MockPageApi api) {
      this(api.baseUrl(), PROTOCOL, null);
    }

    Fixture(MockOffsetApi api) {
      this(api.baseUrl(), null, OFFSET_PROTOCOL);
    }

    private Fixture(String baseUrl, HttpPagination pageProtocol, HttpOffsetPagination offsetProtocol) {
      DatasetQueryPlanner planner = mock(DatasetQueryPlanner.class);
      DatasetResultMapper mapper = mock(DatasetResultMapper.class);
      DataConnectionService connections = mock(DataConnectionService.class);
      ExecutionPermits permits = mock(ExecutionPermits.class);
      when(permits.acquire()).thenReturn(released::incrementAndGet);
      when(connections.lease(CONNECTION_ID)).thenReturn(lease);
      RemoteConnection remote = new RemoteConnection();
      remote.setBaseUrl(baseUrl);
      remote.setAuthType("NONE");
      remote.setEnabled(true);
      RemoteConnectionRepository remotes = mock(RemoteConnectionRepository.class);
      when(remotes.findByTenantIdAndId(TENANT, 42L)).thenReturn(Optional.of(remote));
      var settings = new ConnectionSettings(ConnectorType.HTTP_JSON, "", null, "", "", "", false, false, 42L, 5);
      var http = new RemoteHttpClient(WebClient.builder(), 0, 1, 5000, "", true);
      when(lease.session()).thenReturn(new HttpDataSession(settings, TENANT, remotes, http, mock(SecretProvider.class)));
      var dataset = new DatasetView(1, 1, "players", "Players", List.of(), 0);
      var physical = pageProtocol != null
          ? new ReadRequest("data.items", "/players", List.of("id", "name"), List.of(), List.of(), 200, null, pageProtocol)
          : new ReadRequest("data.items", "/players", List.of("id", "name"), List.of(), List.of(), 200, null, null, offsetProtocol);
      var binding = new BindingView(3, 1, CONNECTION_ID, "binding", "data.items", "/players",
          List.of(), List.of(), List.of(), Distribution.DEDICATED_OBJECT, true, 0, pageProtocol, offsetProtocol);
      var plan = new DatasetQueryPlanner.Prepared(
          dataset, physical, binding, summary(new ExecutionStamp(1, 2, 3, CONNECTION_ID, Map.of())));
      var changed = new DatasetQueryPlanner.Prepared(
          dataset, physical, binding, summary(new ExecutionStamp(1, 2, 3, CONNECTION_ID, Map.of("route", 9L))));
      when(planner.prepare(anyLong(), any(PreviewRequest.class)))
          .thenAnswer(call -> changeStamp.get() ? changed : plan);
      var restricted = new Decision(false, false, null, "revoked");
      var revised = Map.of("id", new FieldDecisionPair(restricted, restricted));
      when(mapper.policySnapshot(any(DatasetQueryPlanner.Prepared.class)))
          .thenAnswer(call -> tightenPolicy.get() ? revised : Map.of());
      var fields = List.of(new Field("id", ValueType.INTEGER, true));
      when(mapper.projectBatch(eq(plan), any(), anyList(), any())).thenAnswer(call ->
          new DatasetResultMapper.ProjectedBatch(fields, call.getArgument(2)));
      factory = new DatasetStreamFactory(planner, mapper, connections, permits);
    }

    private PreviewPlan summary(ExecutionStamp stamp) {
      return new PreviewPlan(1, "Players", "HTTP_JSON", "Route", new Context(null, null, null, null),
          200, 1000000, 5, 0, "PAGINATED", stamp, List.of());
    }
  }

  private PreviewRequest request(int limit) {
    return new PreviewRequest(new Context(null, null, null, null), List.of("id", "name"), List.of(), List.of(), limit);
  }

  private void runAs(Runnable action) {
    authenticate();
    try {
      action.run();
    } finally {
      clearContext();
    }
  }

  private <T> T runAsCall(Supplier<T> action) {
    authenticate();
    try {
      return action.get();
    } finally {
      clearContext();
    }
  }

  private void authenticate() {
    TenantContext.set(TENANT);
    SecurityContextHolder.getContext().setAuthentication(
        new UsernamePasswordAuthenticationToken("developer", "", List.of()));
  }

  private void clearContext() {
    TenantContext.clear();
    SecurityContextHolder.clearContext();
  }

  private void waitUntilPageRequested(MockPageApi api, int page) throws InterruptedException {
    long deadline = System.currentTimeMillis() + 3_000;
    while (api.requestsForPage(page) == 0 && System.currentTimeMillis() < deadline) Thread.sleep(5);
  }

  private void waitUntilOffsetRequested(MockOffsetApi api, long offset) throws InterruptedException {
    long deadline = System.currentTimeMillis() + 3_000;
    while (api.requestsForOffset(offset) == 0 && System.currentTimeMillis() < deadline) Thread.sleep(5);
  }
}
