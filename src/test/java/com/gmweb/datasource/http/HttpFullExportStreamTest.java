package com.gmweb.datasource.http;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.gmweb.datasource.ConnectionFailure;
import com.gmweb.datasource.ConnectionSettings;
import com.gmweb.datasource.ConnectorSessions.Lease;
import com.gmweb.datasource.ConnectorType;
import com.gmweb.datasource.DataConnectionService;
import com.gmweb.datasource.DataContract.Field;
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
import com.gmweb.service.SecretProvider;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.springframework.web.reactive.function.client.WebClient;

/**
 * H03-HTTP-FULL-EXPORT: stream-level admission evidence for the full export gate. The exact read
 * loop an export job runs is driven against the real registered-pagination cursor on the isolated
 * local MockPageApi: a full read must end at the explicit end marker with
 * {@link DatasetStream#confirmedComplete()} true, while a page failure, a budget termination, a
 * cancel or an early close must leave the read unconfirmed — the state the export runner refuses
 * to publish. No real endpoint is involved.
 */
class HttpFullExportStreamTest {
  private static final HttpPagination PROTOCOL =
      new HttpPagination("data.items", "data.has_next", "data.page", "page", "page_size", 100, 10000, 1000000, 100000000, 600000);
  private static final long CONNECTION_ID = 5L;

  private final DatasetQueryPlanner planner = mock(DatasetQueryPlanner.class);
  private final DatasetResultMapper mapper = mock(DatasetResultMapper.class);
  private final DataConnectionService connections = mock(DataConnectionService.class);
  private final ExecutionPermits permits = mock(ExecutionPermits.class);
  private final Lease lease = mock(Lease.class);

  @Test
  void fullExportReadConfirms425RowsAndMatchesTheRemoteContentExactly() throws Exception {
    try (MockPageApi api = new MockPageApi(script -> {})) {
      AtomicInteger released = new AtomicInteger();
      DatasetStream stream = factory(api, PROTOCOL, released).open(1, request(), null, () -> {});
      List<Map<String, Object>> rows = readToCompletion(stream);
      assertThat(stream.confirmedComplete()).isTrue(); // explicit end marker confirmed the read
      assertThat(rows).hasSize(425);
      for (int index = 0; index < 425; index++) {
        assertThat(rows.get(index)).containsEntry("id", index + 1).containsEntry("name", "player-" + (index + 1));
      }
      assertThat(api.paths()).hasSize(5).allMatch(path -> path.contains("page="));
      assertThat(released.get()).isEqualTo(1); // the confirmed end auto-released lease and permit
    }
  }

  /** An empty source whose end marker confirms completion is a complete read of zero rows. */
  @Test
  void emptySourceWithConfirmedEndIsACompleteReadOfZeroRows() throws Exception {
    try (MockPageApi api = new MockPageApi(script -> script.totalRows = 0)) {
      AtomicInteger released = new AtomicInteger();
      DatasetStream stream = factory(api, PROTOCOL, released).open(1, request(), null, () -> {});
      var batch = stream.next(200, 100000);
      assertThat(batch.rows()).isEmpty();
      assertThat(batch.hasMore()).isFalse();
      assertThat(stream.confirmedComplete()).isTrue();
      assertThat(api.paths()).hasSize(1); // the end marker, never a probe page, closed the read
      assertThat(released.get()).isEqualTo(1);
    }
  }

  /** A 429 on a later page recovers within the bounded retry and still completes the full read. */
  @Test
  void rateLimitRecoveryStillCompletesTheFullRead() throws Exception {
    try (MockPageApi api = new MockPageApi(script -> {
      script.rateLimitOnPage = 3;
      script.rateLimitTimes = 1;
      script.retryAfter = "0"; // zero-length backoff keeps the test fast; the cap logic is unchanged
    })) {
      AtomicInteger released = new AtomicInteger();
      DatasetStream stream = factory(api, PROTOCOL, released).open(1, request(), null, () -> {});
      List<Map<String, Object>> rows = readToCompletion(stream);
      assertThat(stream.confirmedComplete()).isTrue();
      assertThat(rows).hasSize(425);
      assertThat(rows.stream().map(row -> row.get("id")).distinct().count()).isEqualTo(425);
      assertThat(api.requestsForPage(3)).isEqualTo(2); // one 429 + one successful retry
      assertThat(released.get()).isEqualTo(1);
    }
  }

  /** A page failure mid-read leaves the read unconfirmed: the export layer must refuse to publish. */
  @Test
  void secondPageFailureLeavesTheReadUnconfirmed() throws Exception {
    try (MockPageApi api = new MockPageApi(script -> script.failOnPage = 2)) {
      AtomicInteger released = new AtomicInteger();
      DatasetStream stream = factory(api, PROTOCOL, released).open(1, request(), null, () -> {});
      assertThatThrownBy(() -> stream.next(200, 100000)).isInstanceOf(ConnectionFailure.class);
      assertThat(api.requestsForPage(2)).isEqualTo(3); // the 5xx retry budget stays with the cursor
      assertThat(stream.confirmedComplete()).isFalse();
      stream.close();
      assertThat(released.get()).isEqualTo(1);
      verify(lease).close();
    }
  }

  /** A registered budget termination keeps its trusted reason and leaves the read unconfirmed. */
  @Test
  void rowBudgetTerminationLeavesTheReadUnconfirmedWithItsTrustedReason() throws Exception {
    try (MockPageApi api = new MockPageApi(script -> {})) {
      AtomicInteger released = new AtomicInteger();
      var rowBudget = new HttpPagination("data.items", "data.has_next", "data.page", "page", "page_size",
          100, 10000, 300, 100000000, 600000);
      DatasetStream stream = factory(api, rowBudget, released).open(1, request(), null, () -> {});
      assertThat(stream.next(200, 100000).rows()).hasSize(200);
      assertThatThrownBy(() -> stream.next(200, 100000))
          .isInstanceOf(PaginationBudgetFailure.class)
          .hasMessageContaining("已达总行数预算");
      assertThat(stream.confirmedComplete()).isFalse();
      stream.close();
      assertThat(released.get()).isEqualTo(1);
    }
  }

  /** Closing (cancelling) before the end marker leaves the read unconfirmed. */
  @Test
  void cancelBeforeTheEndMarkerLeavesTheReadUnconfirmed() throws Exception {
    try (MockPageApi api = new MockPageApi(script -> {})) {
      AtomicInteger released = new AtomicInteger();
      DatasetStream stream = factory(api, PROTOCOL, released).open(1, request(), null, () -> {});
      assertThat(stream.next(200, 100000).rows()).hasSize(200);
      assertThat(stream.confirmedComplete()).isFalse(); // more pages exist
      stream.close(); // a cancel: the remaining pages are never read
      assertThat(stream.confirmedComplete()).isFalse();
      assertThat(released.get()).isEqualTo(1);
    }
  }

  /** Drives the same loop the export runner runs: batches until the terminal one. */
  private List<Map<String, Object>> readToCompletion(DatasetStream stream) throws Exception {
    List<Map<String, Object>> rows = new ArrayList<>();
    boolean complete = false;
    for (int batch = 0; batch < 10 && !complete; batch++) {
      var page = stream.next(200, 100000);
      rows.addAll(page.rows());
      complete = !page.hasMore();
    }
    assertThat(complete).as("the read must reach a terminal batch").isTrue();
    return rows;
  }

  private DatasetQueryPlanner.Prepared plan;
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
    when(mapper.policySnapshot(plan)).thenReturn(Map.of());
    var fields = List.of(new Field("id", ValueType.INTEGER, true), new Field("name", ValueType.STRING, true));
    when(mapper.projectBatch(eq(plan), any(), anyList(), any())).thenAnswer(call ->
        new DatasetResultMapper.ProjectedBatch(fields, call.getArgument(2)));
    return new DatasetStreamFactory(planner, mapper, connections, permits);
  }

  private HttpDataSession httpSession(MockPageApi api) {
    RemoteConnection remote = new RemoteConnection();
    remote.setName("full-export-" + System.nanoTime());
    remote.setBaseUrl(api.baseUrl());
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
