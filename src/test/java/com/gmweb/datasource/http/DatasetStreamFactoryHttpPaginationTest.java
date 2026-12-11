package com.gmweb.datasource.http;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.gmweb.datasource.ConnectionFailure;
import com.gmweb.datasource.ConnectionSettings;
import com.gmweb.datasource.ConnectorSessions.Lease;
import com.gmweb.datasource.ConnectorType;
import com.gmweb.datasource.DataConnectionService;
import com.gmweb.datasource.DataContract.Field;
import com.gmweb.datasource.DataContract.HttpCursorPagination;
import com.gmweb.datasource.DataContract.HttpOffsetPagination;
import com.gmweb.datasource.DataContract.HttpPagination;
import com.gmweb.datasource.DataContract.ReadRequest;
import com.gmweb.datasource.DataContract.ValueType;
import com.gmweb.datasource.PaginationBudgetFailure;
import com.gmweb.model.RemoteConnection;
import com.gmweb.queryexecution.DatasetStream;
import com.gmweb.queryexecution.DatasetStreamFactory;
import com.gmweb.queryexecution.ExecutionPermits;
import com.gmweb.remote.RemoteHttpClient;
import com.gmweb.repo.RemoteConnectionRepository;
import com.gmweb.routing.DatasetQueryPlanner;
import com.gmweb.routing.DatasetResultMapper;
import com.gmweb.routing.RoutingContract.BindingView;
import com.gmweb.routing.RoutingContract.Context;
import com.gmweb.routing.RoutingContract.DatasetView;
import com.gmweb.routing.RoutingContract.Distribution;
import com.gmweb.routing.RoutingContract.ExecutionStamp;
import com.gmweb.routing.RoutingContract.PreviewPlan;
import com.gmweb.routing.RoutingContract.PreviewRequest;
import com.gmweb.routing.cache.PreviewCachePolicySnapshot.FieldDecisionPair;
import com.gmweb.service.FieldPolicyService.Decision;
import com.gmweb.service.SecretProvider;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.springframework.web.reactive.function.client.WebClient;

/**
 * Factory-gate acceptance for the registered HTTP page/pageSize protocol: the stream factory opens
 * a continuous {@link DatasetStream} only when the binding registered {@link HttpPagination} and
 * stays fail-closed otherwise. The execution-layer guard travels into the cursor so every page
 * fetch re-checks authorization and the live connection state before any request leaves, and every
 * abort path releases the lease and the execution permit exactly once. All remote traffic is the
 * isolated local MockPageApi; no real endpoint is involved.
 */
class DatasetStreamFactoryHttpPaginationTest {
  private static final HttpPagination PROTOCOL =
      new HttpPagination("data.items", "data.has_next", "data.page", "page", "page_size", 100, 10000, 1000000, 100000000, 600000);
  private static final HttpOffsetPagination OFFSET_PROTOCOL =
      new HttpOffsetPagination("data.items", "data.has_next", "data.offset", "offset", "limit", 100, 10000, 1000000, 100000000, 600000);
  private static final long CONNECTION_ID = 5L;
  private static final Decision DENIED = new Decision(false, false, null, "revoked");
  private static final Map<String, FieldDecisionPair> TIGHTENED = Map.of("id", new FieldDecisionPair(DENIED, DENIED));

  private final DatasetQueryPlanner planner = mock(DatasetQueryPlanner.class);
  private final DatasetResultMapper mapper = mock(DatasetResultMapper.class);
  private final DataConnectionService connections = mock(DataConnectionService.class);
  private final ExecutionPermits permits = mock(ExecutionPermits.class);
  private final Lease lease = mock(Lease.class);

  @Test
  void unregisteredHttpBindingStillFailsClosedWithoutAnyRemoteRequest() throws Exception {
    try (MockPageApi api = new MockPageApi(script -> {})) {
      AtomicInteger released = new AtomicInteger();
      DatasetStreamFactory factory = factory(api, null, released);
      assertThatThrownBy(() -> factory.open(1, request(), null, () -> {}))
          .isInstanceOf(IllegalArgumentException.class)
          .hasMessageContaining("单次响应预览");
      assertThat(api.paths()).isEmpty(); // rejected before any request leaves
      verify(connections, never()).lease(anyLong()); // and before any connection lease
      assertThat(released.get()).isZero();
    }
  }

  @Test
  void registeredProtocolStreams425RowsThroughTheFactoryWithoutHijackingThePreviewShape() throws Exception {
    try (MockPageApi api = new MockPageApi(script -> {})) {
      AtomicInteger released = new AtomicInteger();
      DatasetStreamFactory factory = factory(api, PROTOCOL, released);
      DatasetStream stream = factory.open(1, request(), null, () -> {});
      List<Map<String, Object>> rows = new ArrayList<>();
      boolean complete = false;
      for (int batch = 0; batch < 10 && !complete; batch++) {
        var page = stream.next(200, 100000);
        rows.addAll(page.rows());
        complete = !page.hasMore();
      }
      assertThat(complete).isTrue();
      assertThat(rows).hasSize(425);
      assertThat(rows.stream().map(row -> row.get("id")).distinct().count()).isEqualTo(425);
      assertThat(api.paths()).hasSize(5).allMatch(path -> path.contains("page=")); // registered page numbers only
      // the protocol dot paths (not the binding namespace) shape the rows, so the same request
      // shape never confuses the single-response preview path with the paginated cursor path
      assertThat(rows.get(0)).containsEntry("name", "player-1");
      assertThatThrownBy(() -> stream.next(200, 100000))
          .isInstanceOf(IllegalStateException.class)
          .hasMessageContaining("查询会话已关闭"); // a confirmed end auto-closes the stream
      assertThat(released.get()).isEqualTo(1);
    }
  }

  @Test
  void cursorLevelGuardFailureBeforePageTwoRequestsNothingMoreAndReleasesEverything() throws Exception {
    try (MockPageApi api = new MockPageApi(script -> {})) {
      AtomicInteger released = new AtomicInteger();
      AtomicInteger guardCalls = new AtomicInteger();
      DatasetStreamFactory factory = factory(api, PROTOCOL, released);
      // Guard calls: open, page 1 (cursor), open-validate, batch-validate, page 2 (cursor). The
      // fifth call is the cursor's per-page guard, so revocation must fire before the page-2
      // request; with the guard not wired into the cursor this call would happen only after it.
      DatasetStream stream = factory.open(1, request(), null, () -> {
        if (guardCalls.incrementAndGet() >= 5) throw new IllegalStateException("当前授权已撤销，请重新运行");
      });
      assertThatThrownBy(() -> stream.next(200, 100000)).isInstanceOf(ConnectionFailure.class);
      assertThat(api.requestsForPage(2)).isZero(); // the revoked page never left the platform
      assertThat(guardCalls.get()).isEqualTo(5);
      stream.close();
      assertThat(released.get()).isEqualTo(1);
      verify(lease, times(1)).close();
    }
  }

  @Test
  void revokedGuardFailsTheNextBatchWithItsOwnMessageAndNoThirdPage() throws Exception {
    try (MockPageApi api = new MockPageApi(script -> {})) {
      AtomicInteger released = new AtomicInteger();
      AtomicBoolean revoked = new AtomicBoolean();
      DatasetStreamFactory factory = factory(api, PROTOCOL, released);
      DatasetStream stream = factory.open(1, request(), null, () -> {
        if (revoked.get()) throw new IllegalStateException("当前授权已撤销，请重新校验后运行");
      });
      assertThat(stream.next(100, 100000).rows()).hasSize(100);
      revoked.set(true);
      assertThatThrownBy(() -> stream.next(100, 100000))
          .isInstanceOf(IllegalStateException.class)
          .hasMessageContaining("已撤销"); // the batch-boundary validate keeps the guard's reason
      assertThat(api.requestsForPage(3)).isZero();
      stream.close();
      assertThat(released.get()).isEqualTo(1);
    }
  }

  @Test
  void connectionDisabledMidStreamStopsTheNextPageRequest() throws Exception {
    try (MockPageApi api = new MockPageApi(script -> {})) {
      AtomicInteger released = new AtomicInteger();
      AtomicInteger checks = new AtomicInteger();
      doAnswer(invocation -> {
        if (checks.incrementAndGet() >= 2) throw new IllegalArgumentException("连接已禁用");
        return null;
      }).when(connections).requireEnabled(CONNECTION_ID);
      DatasetStreamFactory factory = factory(api, PROTOCOL, released);
      DatasetStream stream = factory.open(1, request(), null, () -> {});
      assertThatThrownBy(() -> stream.next(200, 100000)).isInstanceOf(ConnectionFailure.class);
      assertThat(api.requestsForPage(2)).isZero(); // the live enabled check runs before the request
      assertThat(checks.get()).isEqualTo(2);
      stream.close();
      assertThat(released.get()).isEqualTo(1);
    }
  }

  @Test
  void reachingTheCallerRowBudgetExactlyRequestsNoAdditionalPage() throws Exception {
    try (MockPageApi api = new MockPageApi(script -> {})) {
      AtomicInteger released = new AtomicInteger();
      DatasetStreamFactory factory = factory(api, PROTOCOL, released);
      DatasetStream stream = factory.open(1, request(), null, () -> {});
      assertThat(stream.next(200, 400).rows()).hasSize(200);
      assertThatThrownBy(() -> stream.next(200, 400))
          .isInstanceOf(IllegalArgumentException.class)
          .hasMessageContaining("预算"); // fails instead of an unconfirmed "complete" batch
      assertThat(api.requestsForPage(5)).isZero(); // no page 5 just to discover a pending row
      assertThat(api.paths()).hasSize(4);
      stream.close();
      assertThat(released.get()).isEqualTo(1);
    }
  }

  /**
   * H03-UI-BUDGET-01: a registered pagination budget that stops the cursor keeps its trusted,
   * safe reason through the stream boundary (previously every cursor failure became a generic
   * connection failure and the UI sent admins debugging address/TLS/credentials). Covers the
   * request budget mid-stream and the byte budget during the eager first page of the open.
   */
  @Test
  void registeredRequestAndByteBudgetsStayRecognizableAtTheStreamBoundary() throws Exception {
    try (MockPageApi api = new MockPageApi(script -> {})) {
      AtomicInteger released = new AtomicInteger();
      var requestBudget = new HttpPagination("data.items", "data.has_next", "data.page", "page", "page_size",
          100, 1, 1000000, 100000000, 600000);
      DatasetStream stream = factory(api, requestBudget, released).open(1, request(), null, () -> {});
      assertThatThrownBy(() -> stream.next(200, 100000))
          .isInstanceOf(PaginationBudgetFailure.class)
          .hasMessageContaining("超过总请求数预算")
          .hasMessageContaining("调整登记");
      assertThat(api.requestsForPage(2)).isZero(); // no page request past the budget
      stream.close();
      assertThat(released.get()).isEqualTo(1);
    }
    try (MockPageApi api = new MockPageApi(script -> {})) {
      AtomicInteger released = new AtomicInteger();
      var byteBudget = new HttpPagination("data.items", "data.has_next", "data.page", "page", "page_size",
          100, 10000, 1000000, 2048, 600000);
      // the cumulative byte check runs while the cursor eagerly reads the first page at open time
      assertThatThrownBy(() -> factory(api, byteBudget, released).open(1, request(), null, () -> {}))
          .isInstanceOf(PaginationBudgetFailure.class)
          .hasMessageContaining("超过总字节数预算");
      assertThat(api.paths()).hasSize(1);
      assertThat(released.get()).isEqualTo(1); // the failed open released lease and permit
    }
  }

  /** Row and wall-clock budgets trip mid-stream as well and keep the same trusted reason. */
  @Test
  void registeredRowAndDurationBudgetsStayRecognizableMidStream() throws Exception {
    try (MockPageApi api = new MockPageApi(script -> {})) {
      AtomicInteger released = new AtomicInteger();
      var rowBudget = new HttpPagination("data.items", "data.has_next", "data.page", "page", "page_size",
          100, 10000, 300, 100000000, 600000);
      DatasetStream stream = factory(api, rowBudget, released).open(1, request(), null, () -> {});
      assertThat(stream.next(200, 100000).rows()).hasSize(200);
      assertThatThrownBy(() -> stream.next(200, 100000))
          .isInstanceOf(PaginationBudgetFailure.class)
          .hasMessageContaining("已达总行数预算")
          .hasMessageContaining("调整登记");
      assertThat(api.requestsForPage(4)).isZero(); // page 4 is never requested once the budget is reached
      stream.close();
      assertThat(released.get()).isEqualTo(1);
    }
    try (MockPageApi api = new MockPageApi(script -> script.delayMs = 1100)) {
      AtomicInteger released = new AtomicInteger();
      var durationBudget = new HttpPagination("data.items", "data.has_next", "data.page", "page", "page_size",
          100, 10000, 1000000, 100000000, 1000);
      // hard-deadline contract (H03-EXPORT-DURATION-01): the late first page itself is rejected at
      // open time — nothing is delivered, buffered or confirmed past the shared wall-clock budget
      assertThatThrownBy(() -> factory(api, durationBudget, released).open(1, request(), null, () -> {}))
          .isInstanceOf(PaginationBudgetFailure.class)
          .hasMessageContaining("超过总耗时预算")
          .hasMessageContaining("调整登记");
      assertThat(api.paths()).hasSize(1); // budget exhausted: zero further requests
      assertThat(released.get()).isEqualTo(1); // the failed open released lease and permit
    }
  }

  /** A generic remote/driver failure carrying sensitive markers stays masked at the boundary. */
  @Test
  void sensitiveCursorFailuresRemainMaskedAsConnectionFailure() throws Exception {
    try (MockPageApi api = new MockPageApi(script -> {})) {
      AtomicInteger released = new AtomicInteger();
      AtomicInteger guardCalls = new AtomicInteger();
      DatasetStreamFactory factory = factory(api, PROTOCOL, released);
      // the fifth guard call is the cursor's per-page guard on page 2; it "leaks" markers that
      // must never reach the client
      DatasetStream stream = factory.open(1, request(), null, () -> {
        if (guardCalls.incrementAndGet() >= 5)
          throw new IllegalArgumentException("leaked Bearer qa-secret-token and http://127.0.0.1:1/admin?key=raw");
      });
      assertThatThrownBy(() -> stream.next(200, 100000))
          .isInstanceOf(ConnectionFailure.class)
          .hasMessageNotContaining("qa-secret-token")
          .hasMessageNotContaining("127.0.0.1")
          .hasMessageNotContaining("admin");
      assertThat(api.requestsForPage(2)).isZero();
      stream.close();
      assertThat(released.get()).isEqualTo(1);
    }
  }

  @Test
  void dataEndingExactlyAtTheCallerRowBudgetCompletesWithoutAnExtraPage() throws Exception {
    try (MockPageApi api = new MockPageApi(script -> {})) {
      AtomicInteger released = new AtomicInteger();
      DatasetStreamFactory factory = factory(api, PROTOCOL, released);
      DatasetStream stream = factory.open(1, request(), null, () -> {});
      List<Map<String, Object>> rows = new ArrayList<>();
      boolean complete = false;
      for (int batch = 0; batch < 10 && !complete; batch++) {
        var page = stream.next(200, 425); // budget equals the full remote row count
        rows.addAll(page.rows());
        complete = !page.hasMore();
      }
      assertThat(complete).isTrue(); // the confirmed end returns a complete batch, not a failure
      assertThat(rows).hasSize(425);
      assertThat(api.paths()).hasSize(5); // pages 1–5 only
      assertThat(api.requestsForPage(6)).isZero(); // the end marker, not a probe page, closes it
      assertThat(released.get()).isEqualTo(1); // confirmed end auto-released lease and permit
    }
  }

  @Test
  void authenticationFailureAtOpenNeverRetriesAndReleasesLeaseAndPermit() throws Exception {
    try (MockPageApi api = new MockPageApi(script -> script.requiredAuthorization = "Bearer right")) {
      AtomicInteger released = new AtomicInteger();
      DatasetStreamFactory factory = factory(api, PROTOCOL, released);
      assertThatThrownBy(() -> factory.open(1, request(), null, () -> {}))
          .isInstanceOf(IllegalArgumentException.class)
          .hasMessageContaining("认证失败");
      assertThat(api.paths()).hasSize(1); // one request, no retry
      verify(lease, times(1)).close();
      assertThat(released.get()).isEqualTo(1);
    }
  }

  @Test
  void midStreamPageFailureThenCloseAndCancelReleaseResourcesExactlyOnce() throws Exception {
    try (MockPageApi api = new MockPageApi(script -> script.failOnPage = 3)) {
      AtomicInteger released = new AtomicInteger();
      DatasetStreamFactory factory = factory(api, PROTOCOL, released);
      DatasetStream stream = factory.open(1, request(), null, () -> {});
      assertThatThrownBy(() -> stream.next(200, 100000)).isInstanceOf(ConnectionFailure.class);
      assertThat(api.requestsForPage(3)).isEqualTo(3); // 5xx budget retries stay with the cursor
      stream.close();
      stream.close(); // idempotent
      assertThat(released.get()).isEqualTo(1);
      verify(lease, times(1)).close();
      assertThatThrownBy(() -> stream.next(200, 100000))
          .isInstanceOf(IllegalStateException.class)
          .hasMessageContaining("查询会话已关闭");
    }
  }

  // ---------------------------------------------------------------------------
  // H03-POLICY-01: every HTTP page request must be preceded by the full policy
  // review (planner execution stamp plus field-policy fingerprint), not only by
  // the caller guard and the connection-enabled check. The counter-examples
  // change the live policy/stamp exactly between the batch-front validate of a
  // single next() call and the lookahead page request, so only a per-page review
  // can stop page 2.
  // ---------------------------------------------------------------------------

  @Test
  void firstPageBufferedDuringAPolicyChangeDoesNotOpenAStream() throws Exception {
    try (MockPageApi api = new MockPageApi(script -> {})) {
      AtomicInteger released = new AtomicInteger();
      DatasetStreamFactory factory = factory(api, PROTOCOL, released);
      when(mapper.policySnapshot(any(DatasetQueryPlanner.Prepared.class)))
          .thenAnswer(call -> api.requestsForPage(1) == 0 ? Map.of() : TIGHTENED);

      try (var stream = factory.open(1, request(), null, () -> {})) {
        throw new AssertionError("The changed policy still allowed an opened stream");
      } catch (IllegalStateException refusal) {
        assertThat(refusal).hasMessageContaining("脱敏");
      }
      assertThat(api.requestsForPage(1)).isEqualTo(1);
      assertThat(api.requestsForPage(2)).isZero();
      assertThat(released.get()).isEqualTo(1);
      verify(lease).close();
    }
  }

  @Test
  void fieldPolicyChangeMidBatchStopsTheNextPageRequest() throws Exception {
    try (MockPageApi api = new MockPageApi(script -> {})) {
      AtomicInteger released = new AtomicInteger();
      AtomicInteger policyReads = new AtomicInteger();
      DatasetStreamFactory factory = factory(api, PROTOCOL, released);
      // The live policy store (mocked here) tightens between the batch-front
      // validate and the lookahead page request of the same next() call.
      // The shared snapshot is captured once. Reads 2–4 check page 1, open and batch entry.
      // Read 5 is the page-2 guard and must stop its request before dispatch.
      when(mapper.policySnapshot(any(DatasetQueryPlanner.Prepared.class)))
          .thenAnswer(call -> policyReads.incrementAndGet() >= 5 ? TIGHTENED : Map.of());
      DatasetStream stream = factory.open(1, request(), null, () -> {});
      assertThatThrownBy(() -> stream.next(200, 100000)).isInstanceOf(ConnectionFailure.class);
      assertThat(api.requestsForPage(2)).isZero(); // page 2 never left the platform
      stream.close(); // the failure path must still release every resource exactly once
      assertThat(released.get()).isEqualTo(1);
      verify(lease, times(1)).close();
    }
  }

  @Test
  void routingVersionChangeMidBatchStopsTheNextPageRequest() throws Exception {
    try (MockPageApi api = new MockPageApi(script -> {})) {
      AtomicInteger released = new AtomicInteger();
      AtomicInteger preparations = new AtomicInteger();
      DatasetStreamFactory factory = factory(api, PROTOCOL, released);
      // Re-planning (mocked live planner) returns changed routing versions after
      // the batch-front validate: 1 open, 2 page-1 guard, 3 open validate,
      // 4 batch-front validate, 5 page-2 guard — read 5 must observe the change.
      when(planner.prepare(anyLong(), any(PreviewRequest.class))).thenAnswer(call ->
          preparations.incrementAndGet() >= 5 ? changedPlan() : planForStubbing());
      DatasetStream stream = factory.open(1, request(), null, () -> {});
      assertThatThrownBy(() -> stream.next(200, 100000)).isInstanceOf(ConnectionFailure.class);
      assertThat(api.requestsForPage(2)).isZero();
      stream.close();
      assertThat(released.get()).isEqualTo(1);
      verify(lease, times(1)).close();
    }
  }

  @Test
  void fieldPolicyChangeBetweenBatchesStopsTheNextBatchBeforeNewRequests() throws Exception {
    try (MockPageApi api = new MockPageApi(script -> {})) {
      AtomicInteger released = new AtomicInteger();
      AtomicBoolean tightened = new AtomicBoolean();
      DatasetStreamFactory factory = factory(api, PROTOCOL, released);
      when(mapper.policySnapshot(any(DatasetQueryPlanner.Prepared.class)))
          .thenAnswer(call -> tightened.get() ? TIGHTENED : Map.of());
      DatasetStream stream = factory.open(1, request(), null, () -> {});
      assertThat(stream.next(100, 100000).rows()).hasSize(100); // batch 1 still fine (page 2 lookahead included)
      tightened.set(true); // the policy store changes between the two batches
      assertThatThrownBy(() -> stream.next(100, 100000))
          .isInstanceOf(IllegalStateException.class)
          .hasMessageContaining("字段权限或脱敏规则已变化");
      assertThat(api.requestsForPage(3)).isZero(); // the revoked batch requests nothing new
      stream.close();
      assertThat(released.get()).isEqualTo(1);
      verify(lease, times(1)).close();
    }
  }

  // ---------------------------------------------------------------------------
  // H03-CANCEL-01: a cross-thread close must cancel the in-flight HTTP request
  // instead of waiting for the blocked page, and the close chain must release
  // the lease and the execution permit exactly once.
  // ---------------------------------------------------------------------------

  @Test
  void closeFromAnotherThreadWhileAPageIsInFlightCancelsTheRequestAndReleasesOnce() throws Exception {
    try (MockPageApi api = new MockPageApi(script -> {
      script.delayOnPage = 2;
      script.delayOnPageMs = 15_000; // fallback if the test cannot release the parked page
      script.delayRelease = new CountDownLatch(1);
    })) {
      try {
        AtomicInteger released = new AtomicInteger();
        DatasetStreamFactory factory = factory(api, PROTOCOL, released);
        DatasetStream stream = factory.open(1, request(), null, () -> {});
        CountDownLatch readerDone = new CountDownLatch(1);
        AtomicReference<Object> outcome = new AtomicReference<>();
        Thread reader = new Thread(() -> {
          try {
            outcome.set(stream.next(200, 100000)); // blocks on the in-flight page-2 request
          } catch (Throwable failure) {
            outcome.set(failure);
          } finally {
            readerDone.countDown();
          }
        });
        reader.start();
        long deadline = System.currentTimeMillis() + 2_000;
        while (api.requestsForPage(2) == 0 && System.currentTimeMillis() < deadline) Thread.sleep(10);
        assertThat(api.requestsForPage(2)).isEqualTo(1); // the page is parked server-side
        CountDownLatch closeDone = new CountDownLatch(1);
        Thread closer = new Thread(() -> {
          stream.close(); // must not wait for the blocked page; releases lease and permit once
          closeDone.countDown();
        });
        closer.start();
        assertThat(closeDone.await(2, TimeUnit.SECONDS))
            .as("close must return without waiting for the in-flight page")
            .isTrue();
        assertThat(readerDone.await(2, TimeUnit.SECONDS))
            .as("close must free the blocked reader within the bounded wait")
            .isTrue();
        assertThat(outcome.get()).isInstanceOf(Throwable.class); // no batch is published after cancel
        verify(lease, times(1)).close();
        assertThat(released.get()).isEqualTo(1);
      } finally {
        api.releaseDelayedResponses();
        api.awaitQuiesce(2_000);
      }
    }
  }

  // ---------------------------------------------------------------------------
  // H03-HTTP-OFFSET (D05 §11 R31/R32/R33/R36): the offset/limit twins of the
  // factory-gate landings — the same shared transport, guard wiring and
  // fail-closed gate, driven by windows instead of pages.
  // ---------------------------------------------------------------------------

  /** The offset twin of the page stream: 425 rows across the five registered windows. */
  @Test
  void offsetRegisteredProtocolStreams425RowsThroughTheFactory() throws Exception {
    try (MockOffsetApi api = new MockOffsetApi(script -> {
      script.totalRows = 425;
      script.limit = 100;
    })) {
      AtomicInteger released = new AtomicInteger();
      DatasetStreamFactory factory = offsetFactory(api, OFFSET_PROTOCOL, released);
      DatasetStream stream = factory.open(1, request(), null, () -> {});
      List<Map<String, Object>> rows = new ArrayList<>();
      boolean complete = false;
      for (int batch = 0; batch < 10 && !complete; batch++) {
        var window = stream.next(200, 100000);
        rows.addAll(window.rows());
        complete = !window.hasMore();
      }
      assertThat(complete).isTrue();
      assertThat(rows).hasSize(425);
      assertThat(rows.stream().map(row -> row.get("id")).distinct().count()).isEqualTo(425);
      // every request is built from the registration: fixed limit, offset advancing by it
      assertThat(api.paths()).hasSize(5).allMatch(path -> path.startsWith("/players?offset="));
      assertThat(api.requestsForOffset(0)).isEqualTo(1);
      assertThat(api.requestsForOffset(400)).isEqualTo(1);
      assertThat(api.requestsForOffset(500)).isZero(); // the end marker, not an extra window, closes it
      assertThat(released.get()).isEqualTo(1); // confirmed end auto-released lease and permit
    }
  }

  /**
   * R36: a physical request carrying both protocols — whatever produced it — is rejected
   * fail-closed at the session boundary inside the real factory chain, before any request leaves
   * and with the lease/permit already released.
   */
  @Test
  void offsetRequestCarryingBothProtocolsFailsClosedInsideTheFactoryChain() throws Exception {
    try (MockOffsetApi api = new MockOffsetApi(script -> {
      script.totalRows = 425;
      script.limit = 100;
    })) {
      AtomicInteger released = new AtomicInteger();
      offsetFactory(api, OFFSET_PROTOCOL, released); // wires the shared planner/mapper stubs
      // rebuild the physical request with both protocols on top of the wired plan
      var both = new ReadRequest("data.items", "/players", List.of("id", "name"), List.of(), List.of(), 200, null,
          PROTOCOL, OFFSET_PROTOCOL);
      var stamp = new ExecutionStamp(1, 2, 3, CONNECTION_ID, Map.of());
      var binding = new BindingView(3, 1, CONNECTION_ID, "binding", "data.items", "/players",
          List.of(), List.of(), List.of(), Distribution.DEDICATED_OBJECT, true, 0, PROTOCOL, OFFSET_PROTOCOL);
      var dataset = new DatasetView(1, 1, "players", "Players", List.of(), 0);
      when(planner.prepare(anyLong(), any(PreviewRequest.class))).thenReturn(new DatasetQueryPlanner.Prepared(
          dataset, both, binding,
          new PreviewPlan(1, "Players", "HTTP_JSON", "Route", new Context(null, null, null, null),
              200, 1000000, 5, 0, "PAGINATED", stamp, List.of())));
      DatasetStreamFactory factory = new DatasetStreamFactory(planner, mapper, connections, permits);
      assertThatThrownBy(() -> factory.open(1, request(), null, () -> {}))
          .isInstanceOf(IllegalArgumentException.class)
          .hasMessageContaining("同时登记了多种分页协议");
      assertThat(api.paths()).isEmpty(); // rejected before any request leaves
      verify(lease, times(1)).close(); // the failed open still released lease and permit
      assertThat(released.get()).isEqualTo(1);
    }
  }

  /** R31: a live field-policy change between the batch-front validate and the next window stops it. */
  @Test
  void offsetFieldPolicyChangeMidBatchStopsTheNextWindowRequest() throws Exception {
    try (MockOffsetApi api = new MockOffsetApi(script -> {
      script.totalRows = 425;
      script.limit = 100;
    })) {
      AtomicInteger released = new AtomicInteger();
      AtomicInteger policyReads = new AtomicInteger();
      DatasetStreamFactory factory = offsetFactory(api, OFFSET_PROTOCOL, released);
      // Same guard sequence as the page twin: read 5 is the window-2 guard inside the same
      // next() call; without the per-window review the window request would already be gone.
      when(mapper.policySnapshot(any(DatasetQueryPlanner.Prepared.class)))
          .thenAnswer(call -> policyReads.incrementAndGet() >= 5 ? TIGHTENED : Map.of());
      DatasetStream stream = factory.open(1, request(), null, () -> {});
      assertThatThrownBy(() -> stream.next(200, 100000)).isInstanceOf(ConnectionFailure.class);
      assertThat(api.requestsForOffset(100)).as("window 2 never left the platform").isZero();
      stream.close();
      assertThat(released.get()).isEqualTo(1);
      verify(lease, times(1)).close();
    }
  }

  /** R33: a live routing/version change observed at the re-plan stops the next window request. */
  @Test
  void offsetRoutingVersionChangeMidBatchStopsTheNextWindowRequest() throws Exception {
    try (MockOffsetApi api = new MockOffsetApi(script -> {
      script.totalRows = 425;
      script.limit = 100;
    })) {
      AtomicInteger released = new AtomicInteger();
      AtomicInteger preparations = new AtomicInteger();
      DatasetStreamFactory factory = offsetFactory(api, OFFSET_PROTOCOL, released);
      // Same re-plan sequence as the page twin: preparation 5 is the window-2 guard re-plan.
      when(planner.prepare(anyLong(), any(PreviewRequest.class))).thenAnswer(call ->
          preparations.incrementAndGet() >= 5 ? changedPlan() : planForStubbing());
      DatasetStream stream = factory.open(1, request(), null, () -> {});
      assertThatThrownBy(() -> stream.next(200, 100000)).isInstanceOf(ConnectionFailure.class);
      assertThat(api.requestsForOffset(100)).isZero();
      stream.close();
      assertThat(released.get()).isEqualTo(1);
      verify(lease, times(1)).close();
    }
  }

  /** R32: the live connection-enabled check stops the next window request before it leaves. */
  @Test
  void offsetConnectionDisabledMidStreamStopsTheNextWindowRequest() throws Exception {
    try (MockOffsetApi api = new MockOffsetApi(script -> {
      script.totalRows = 425;
      script.limit = 100;
    })) {
      AtomicInteger released = new AtomicInteger();
      AtomicInteger checks = new AtomicInteger();
      doAnswer(invocation -> {
        if (checks.incrementAndGet() >= 2) throw new IllegalArgumentException("连接已禁用");
        return null;
      }).when(connections).requireEnabled(CONNECTION_ID);
      DatasetStreamFactory factory = offsetFactory(api, OFFSET_PROTOCOL, released);
      DatasetStream stream = factory.open(1, request(), null, () -> {});
      assertThatThrownBy(() -> stream.next(200, 100000)).isInstanceOf(ConnectionFailure.class);
      assertThat(api.requestsForOffset(100)).as("the live enabled check runs before the request").isZero();
      assertThat(checks.get()).isEqualTo(2);
      stream.close();
      assertThat(released.get()).isEqualTo(1);
    }
  }

  // ---------------------------------------------------------------------------
  // H03-HTTP-CURSOR (R1): the cursor/limit twins of the factory-gate landings —
  // the same shared transport, guard wiring and fail-closed gate, driven by
  // server-returned opaque cursors instead of page numbers or offsets.
  // ---------------------------------------------------------------------------

  private static final HttpCursorPagination CURSOR_PROTOCOL =
      new HttpCursorPagination("data.items", "data.has_next", "data.next_cursor", "cursor", null,
          100, 10000, 1000000, 100000000, 600000);

  /** The cursor twin of the stream: 425 rows across the five cursor pages. */
  @Test
  void cursorRegisteredProtocolStreams425RowsThroughTheFactory() throws Exception {
    try (MockCursorApi api = new MockCursorApi(script -> {})) {
      AtomicInteger released = new AtomicInteger();
      DatasetStreamFactory factory = cursorFactory(api, CURSOR_PROTOCOL, released);
      DatasetStream stream = factory.open(1, request(), null, () -> {});
      List<Map<String, Object>> rows = new ArrayList<>();
      boolean complete = false;
      for (int batch = 0; batch < 10 && !complete; batch++) {
        var page = stream.next(200, 100000);
        rows.addAll(page.rows());
        complete = !page.hasMore();
      }
      assertThat(complete).isTrue();
      assertThat(rows).hasSize(425);
      assertThat(rows.stream().map(row -> row.get("id")).distinct().count()).isEqualTo(425);
      // every request is built from the registration: the first carries no cursor, the rest
      // carry exactly the server-returned token in the registered parameter
      assertThat(api.paths()).hasSize(5);
      assertThat(api.paths().get(0)).isEqualTo("/players");
      assertThat(api.paths().get(1)).isEqualTo("/players?cursor=cur-1");
      assertThat(api.paths().get(4)).isEqualTo("/players?cursor=cur-4");
      assertThat(api.requestsForCursor("cur-4")).isEqualTo(1);
      assertThat(released.get()).isEqualTo(1); // confirmed end auto-released lease and permit
    }
  }

  /** A third-page duplicate cursor fails the stream with the masked connection failure. */
  @Test
  void cursorDuplicateCursorFailsTheStreamAndReleasesEverything() throws Exception {
    try (MockCursorApi api = new MockCursorApi(script -> {
      script.cursorOverride = "cur-1"; // page 3 (which consumed cur-2) echoes page 2's token
      script.cursorOverrideOnPage = 3;
    })) {
      AtomicInteger released = new AtomicInteger();
      DatasetStreamFactory factory = cursorFactory(api, CURSOR_PROTOCOL, released);
      DatasetStream stream = factory.open(1, request(), null, () -> {});
      assertThat(stream.next(100, 100000).rows()).hasSize(100); // batch 1 = page 1 only
      assertThatThrownBy(() -> stream.next(200, 100000)).isInstanceOf(ConnectionFailure.class);
      assertThat(api.paths()).hasSize(3); // the duplicated token is never re-requested
      assertThat(api.paths().stream().filter(path -> path.endsWith("cursor=cur-1")).count()).isEqualTo(1);
      stream.close();
      assertThat(released.get()).isEqualTo(1);
      verify(lease, times(1)).close();
    }
  }

  /** The cursor twin of the policy-change landing: page 2's guard re-check stops its request. */
  @Test
  void cursorFieldPolicyChangeMidBatchStopsTheNextPageRequest() throws Exception {
    try (MockCursorApi api = new MockCursorApi(script -> {})) {
      AtomicInteger released = new AtomicInteger();
      AtomicInteger policyReads = new AtomicInteger();
      DatasetStreamFactory factory = cursorFactory(api, CURSOR_PROTOCOL, released);
      // Same guard sequence as the page twin: read 5 is the page-2 guard inside the same
      // next() call; without the per-page review the request would already be gone.
      when(mapper.policySnapshot(any(DatasetQueryPlanner.Prepared.class)))
          .thenAnswer(call -> policyReads.incrementAndGet() >= 5 ? TIGHTENED : Map.of());
      DatasetStream stream = factory.open(1, request(), null, () -> {});
      assertThatThrownBy(() -> stream.next(200, 100000)).isInstanceOf(ConnectionFailure.class);
      assertThat(api.requestsForCursor("cur-1")).as("page 2 never left the platform").isZero();
      stream.close();
      assertThat(released.get()).isEqualTo(1);
      verify(lease, times(1)).close();
    }
  }

  /** The cursor twin of the exact row budget: no extra page just to discover a pending row. */
  @Test
  void cursorDataEndingExactlyAtTheCallerRowBudgetCompletesWithoutAnExtraPage() throws Exception {
    try (MockCursorApi api = new MockCursorApi(script -> {})) {
      AtomicInteger released = new AtomicInteger();
      DatasetStreamFactory factory = cursorFactory(api, CURSOR_PROTOCOL, released);
      DatasetStream stream = factory.open(1, request(), null, () -> {});
      List<Map<String, Object>> rows = new ArrayList<>();
      boolean complete = false;
      for (int batch = 0; batch < 10 && !complete; batch++) {
        var page = stream.next(200, 425); // budget equals the full remote row count
        rows.addAll(page.rows());
        complete = !page.hasMore();
      }
      assertThat(complete).isTrue();
      assertThat(rows).hasSize(425);
      assertThat(api.paths()).hasSize(5);
      assertThat(api.requestsForCursor("cur-5")).isZero(); // the end marker, not a probe page
      assertThat(released.get()).isEqualTo(1);
    }
  }

  /** Builds the factory over a mocked planner/mapper and a real HTTP session on the local test API. */
  private DatasetQueryPlanner.Prepared plan;
  private DatasetQueryPlanner.Prepared planForStubbing() { return plan; }

  /** Same prepared plan but with changed routing versions, simulating a live route/binding edit. */
  private DatasetQueryPlanner.Prepared changedPlan() {
    var stamp = new ExecutionStamp(1, 2, 3, CONNECTION_ID, Map.of("dataset", 99L));
    var summary = new PreviewPlan(1, "Players", "HTTP_JSON", "Route", new Context(null, null, null, null),
        200, 1000000, 5, 0, "PAGINATED", stamp, List.of());
    return new DatasetQueryPlanner.Prepared(plan.dataset(), plan.physical(), plan.binding(), summary);
  }
  private DatasetStreamFactory factory(MockPageApi api, HttpPagination protocol, AtomicInteger released) throws Exception {
    when(permits.acquire()).thenReturn(released::incrementAndGet);
    when(connections.lease(CONNECTION_ID)).thenReturn(lease);
    var session = httpSession(api); // build before stubbing: nested when() inside thenReturn() is unfinished stubbing
    when(lease.session()).thenReturn(session);
    var dataset = new DatasetView(1, 1, "players", "Players", List.of(), 0);
    var physical = new ReadRequest("data.items", "/players", List.of("id", "name"), List.of(), List.of(), 200, null, protocol);
    var stamp = new ExecutionStamp(1, 2, 3, CONNECTION_ID, Map.of());
    var binding = new BindingView(3, 1, CONNECTION_ID, "binding", "data.items", "/players",
        List.of(), List.of(), List.of(), Distribution.DEDICATED_OBJECT, true, 0, protocol);
    var summary = new PreviewPlan(1, "Players", "HTTP_JSON", "Route", new Context(null, null, null, null),
        200, 1000000, 5, 0, "PAGINATED", stamp, List.of());
    plan = new DatasetQueryPlanner.Prepared(dataset, physical, binding, summary);
    when(planner.prepare(anyLong(), any(PreviewRequest.class))).thenReturn(plan);
    stubProjection(plan);
    return new DatasetStreamFactory(planner, mapper, connections, permits);
  }

  /** The offset twin of {@link #factory}: same gate wiring, offset/limit registration. */
  private DatasetStreamFactory offsetFactory(MockOffsetApi api, HttpOffsetPagination protocol, AtomicInteger released)
      throws Exception {
    when(permits.acquire()).thenReturn(released::incrementAndGet);
    when(connections.lease(CONNECTION_ID)).thenReturn(lease);
    var session = httpSession(api.baseUrl());
    when(lease.session()).thenReturn(session);
    var dataset = new DatasetView(1, 1, "players", "Players", List.of(), 0);
    var physical = new ReadRequest("data.items", "/players", List.of("id", "name"), List.of(), List.of(), 200, null, null, protocol);
    var stamp = new ExecutionStamp(1, 2, 3, CONNECTION_ID, Map.of());
    var binding = new BindingView(3, 1, CONNECTION_ID, "binding", "data.items", "/players",
        List.of(), List.of(), List.of(), Distribution.DEDICATED_OBJECT, true, 0, null, protocol);
    var summary = new PreviewPlan(1, "Players", "HTTP_JSON", "Route", new Context(null, null, null, null),
        200, 1000000, 5, 0, "PAGINATED", stamp, List.of());
    plan = new DatasetQueryPlanner.Prepared(dataset, physical, binding, summary);
    when(planner.prepare(anyLong(), any(PreviewRequest.class))).thenReturn(plan);
    stubProjection(plan);
    return new DatasetStreamFactory(planner, mapper, connections, permits);
  }

  /** The cursor twin of {@link #factory}: same gate wiring, cursor-token registration. */
  private DatasetStreamFactory cursorFactory(MockCursorApi api, HttpCursorPagination protocol, AtomicInteger released)
      throws Exception {
    when(permits.acquire()).thenReturn(released::incrementAndGet);
    when(connections.lease(CONNECTION_ID)).thenReturn(lease);
    var session = httpSession(api.baseUrl());
    when(lease.session()).thenReturn(session);
    var dataset = new DatasetView(1, 1, "players", "Players", List.of(), 0);
    var physical = new ReadRequest("data.items", "/players", List.of("id", "name"), List.of(), List.of(), 200, null, null, null, protocol);
    var stamp = new ExecutionStamp(1, 2, 3, CONNECTION_ID, Map.of());
    var binding = new BindingView(3, 1, CONNECTION_ID, "binding", "data.items", "/players",
        List.of(), List.of(), List.of(), Distribution.DEDICATED_OBJECT, true, 0, null, null, protocol);
    var summary = new PreviewPlan(1, "Players", "HTTP_JSON", "Route", new Context(null, null, null, null),
        200, 1000000, 5, 0, "PAGINATED", stamp, List.of());
    plan = new DatasetQueryPlanner.Prepared(dataset, physical, binding, summary);
    when(planner.prepare(anyLong(), any(PreviewRequest.class))).thenReturn(plan);
    stubProjection(plan);
    return new DatasetStreamFactory(planner, mapper, connections, permits);
  }

  private void stubProjection(DatasetQueryPlanner.Prepared prepared) {
    when(mapper.policySnapshot(prepared)).thenReturn(Map.of());
    var fields = List.of(new Field("id", ValueType.INTEGER, true), new Field("name", ValueType.STRING, true));
    when(mapper.projectBatch(eq(prepared), any(), anyList(), any())).thenAnswer(call ->
        new DatasetResultMapper.ProjectedBatch(fields, call.getArgument(2)));
  }

  private HttpDataSession httpSession(MockPageApi api) {
    return httpSession(api.baseUrl());
  }

  private HttpDataSession httpSession(String baseUrl) {
    RemoteConnection remote = new RemoteConnection();
    remote.setName("factory-pagination-" + System.nanoTime());
    remote.setBaseUrl(baseUrl);
    remote.setAuthType("BEARER");
    remote.setSecretReferenceId(3L);
    remote.setEnabled(true);
    RemoteConnectionRepository remotes = mock(RemoteConnectionRepository.class);
    when(remotes.findByTenantIdAndId(7L, 42L)).thenReturn(Optional.of(remote));
    RemoteHttpClient http = new RemoteHttpClient(WebClient.builder(), 0, 1, 5000, "", true);
    SecretProvider secrets = mock(SecretProvider.class);
    when(secrets.resolve(7L, 3L)).thenReturn("fixture-token");
    ConnectionSettings settings = new ConnectionSettings(ConnectorType.HTTP_JSON, "", null, "", "", "", false, false, 42L, 5);
    return new HttpDataSession(settings, 7L, remotes, http, secrets);
  }

  private PreviewRequest request() {
    return new PreviewRequest(new Context(null, null, null, null), List.of("id", "name"), List.of(), List.of(), 200);
  }
}
