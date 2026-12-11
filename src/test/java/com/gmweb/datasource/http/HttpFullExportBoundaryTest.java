package com.gmweb.datasource.http;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.gmweb.datasource.ConnectionSettings;
import com.gmweb.datasource.ConnectorSessions;
import com.gmweb.datasource.ConnectorType;
import com.gmweb.datasource.DataConnectionService;
import com.gmweb.datasource.DataContract.Field;
import com.gmweb.datasource.DataContract.HttpPagination;
import com.gmweb.datasource.DataContract.ReadRequest;
import com.gmweb.datasource.DataContract.ValueType;
import com.gmweb.model.RemoteConnection;
import com.gmweb.queryexecution.DatasetJob;
import com.gmweb.queryexecution.DatasetJobRunner;
import com.gmweb.queryexecution.DatasetJobStore;
import com.gmweb.queryexecution.DatasetStreamFactory;
import com.gmweb.queryexecution.ExecutionContract;
import com.gmweb.queryexecution.ExecutionLimits;
import com.gmweb.queryexecution.ExecutionPermits;
import com.gmweb.queryexecution.ExportArtifacts;
import com.gmweb.queryexecution.ExportPolicy;
import com.gmweb.remote.RemoteHttpClient;
import com.gmweb.repo.RemoteConnectionRepository;
import com.gmweb.routing.*;
import com.gmweb.routing.RoutingContract.*;
import com.gmweb.service.AuditService;
import com.gmweb.service.SecretProvider;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.web.reactive.function.client.WebClient;

/**
 * H03-HTTP-FULL-EXPORT: budget and page-echo integrity of the full export chain — real
 * HttpDataSession, HttpPaginationCursor, DatasetStream, DatasetJobRunner and artifact writer over
 * a controlled local HTTP API. The planner, authorization, lease and job persistence stay isolated
 * mocks: this proves the read/publish path, not the real authorization system or a vendor
 * endpoint. Counterexamples (integrated from the V01/V02 reviews, plus cumulative/exact byte
 * cases): a wall-clock budget crossed by the first or a later final page — by the network or by
 * response processing itself — an oversized error body, page echoes that only survive a narrowing
 * conversion or exact-numeric parsing, and cumulative success bodies beyond the registered bytes
 * must all fail the export with no downloadable file; a timely two-page export still publishes
 * its complete CSV.
 */
class HttpFullExportBoundaryTest {
  @TempDir Path directory;

  // -- duration: one shared deadline for the whole read, including the final page -------------

  @Test
  void lateFirstAndFinalPageMustNotPublish() throws Exception {
    try (MockWebServer api = new MockWebServer()) {
      api.enqueue(page("1", false).setBodyDelay(2500, TimeUnit.MILLISECONDS));
      api.start();
      Outcome result = export(api, protocol(2000, 100000));
      assertThat(api.getRequestCount()).isEqualTo(1);
      assertThat(result.elapsedMillis())
          .as("the shared deadline cuts the run near the registered budget, not at the page timeout")
          .isGreaterThanOrEqualTo(2000);
      assertRejected(result);
    }
  }

  @Test
  void lateSecondAndFinalPageMustNotPublish() throws Exception {
    try (MockWebServer api = new MockWebServer()) {
      api.enqueue(page("1", true));
      api.enqueue(page("2", false).setBodyDelay(2500, TimeUnit.MILLISECONDS));
      api.start();
      Outcome result = export(api, protocol(2000, 100000));
      assertThat(api.getRequestCount()).isEqualTo(2);
      assertThat(result.elapsedMillis()).isGreaterThanOrEqualTo(2000);
      assertRejected(result);
    }
  }

  // -- bytes: every received response body counts, error bodies included ----------------------

  @ParameterizedTest
  @ValueSource(ints = {429, 503})
  void retryResponseBytesMustCountTowardTotalBudget(int status) throws Exception {
    try (MockWebServer api = new MockWebServer()) {
      api.enqueue(new MockResponse().setResponseCode(status)
          .setHeader("Retry-After", "0").setBody("x".repeat(2048)));
      api.enqueue(page("1", false));
      api.start();
      Outcome result = export(api, protocol(600000, 1024));
      assertRejected(result);
      assertThat(api.getRequestCount()).as("no retry after exceeding byte budget").isEqualTo(1);
    }
  }

  @Test
  void cumulativeSuccessResponseBytesBeyondTheBudgetMustNotPublish() throws Exception {
    try (MockWebServer api = new MockWebServer()) {
      api.enqueue(page("1", true, 700));
      api.enqueue(page("2", false, 700)); // 700 + 700 > 1024
      api.start();
      Outcome result = export(api, protocol(600000, 1024));
      assertRejected(result);
      assertThat(api.getRequestCount()).isEqualTo(2);
    }
  }

  @Test
  void cumulativeResponseBytesExactlyAtTheBudgetStillPublish() throws Exception {
    try (MockWebServer api = new MockWebServer()) {
      api.enqueue(page("1", true, 700));
      api.enqueue(page("2", false, 324)); // 700 + 324 == 1024
      api.start();
      Outcome result = export(api, protocol(600000, 1024));
      assertThat(result.succeeded()).isTrue();
      assertThat(result.files()).hasSize(1);
      assertThat(Files.readString(result.files().get(0)))
          .contains("player-1", "player-2");
      assertThat(api.getRequestCount()).isEqualTo(2);
    }
  }

  // -- page echo: lossless integer equality, no narrowing --------------------------------------

  @ParameterizedTest
  @ValueSource(strings = {"1.5", "4294967297", "1.0000000000000001", "0.99999999999999999", "1.0000000000000001e0"})
  void nonMatchingNumericEchoMustNotPublish(String echo) throws Exception {
    try (MockWebServer api = new MockWebServer()) {
      api.enqueue(page(echo, false));
      api.start();
      Outcome result = export(api, protocol(600000, 100000));
      assertThat(api.getRequestCount()).isEqualTo(1);
      assertRejected(result);
    }
  }

  // -- H03-EXPORT-DURATION-01: processing itself may not cross the shared deadline -------------

  /**
   * The final page's response arrives inside the budget, but processing it (field inference
   * here) crosses the deadline: the job must fail without a downloadable file — the V02 review
   * counterexample, integrated.
   */
  @Test
  void deadlineCrossedInsideResponseProcessingMustNotPublish() throws Exception {
    try (MockWebServer api = new MockWebServer();
        HttpProcessingPause pause = HttpProcessingPause.insideFieldInference(1100)) {
      api.enqueue(page("1", false));
      api.start();
      Outcome result = export(api, protocol(1000, 100000));
      assertThat(api.getRequestCount()).isEqualTo(1);
      assertThat(result.elapsedMillis()).isGreaterThanOrEqualTo(1100);
      assertRejected(result);
    }
  }

  /**
   * A later final page whose processing crosses the deadline fails the export even though the
   * first page was committed inside the budget; no request follows the breach.
   */
  @Test
  void deadlineCrossedWhileProcessingALaterFinalPageMustNotPublish() throws Exception {
    try (MockWebServer api = new MockWebServer();
        HttpProcessingPause pause = HttpProcessingPause.onEndMarkerResolution(2, "data.has_next", 1500)) {
      api.enqueue(page("1", true));
      api.enqueue(page("2", false));
      api.start();
      Outcome result = export(api, protocol(1000, 100000));
      assertThat(api.getRequestCount())
          .as("page 2 is requested and rejected; the breach forbids any further request")
          .isBetween(1, 2);
      assertRejected(result);
    }
  }

  /** A processing pause that stays inside the budget is not a breach: the export still publishes. */
  @Test
  void processingPauseWithinTheBudgetStillPublishes() throws Exception {
    try (MockWebServer api = new MockWebServer();
        HttpProcessingPause pause = HttpProcessingPause.insideFieldInference(200)) {
      api.enqueue(page("1", true));
      api.enqueue(page("2", false));
      api.start();
      Outcome result = export(api, protocol(600000, 100000));
      assertThat(result.succeeded()).isTrue();
      assertThat(result.files()).hasSize(1);
      assertThat(Files.readString(result.files().get(0))).contains("player-1", "player-2");
    }
  }

  // -- positive control ------------------------------------------------------------------------

  @Test
  void ordinaryTwoPageExportStillPublishes() throws Exception {
    try (MockWebServer api = new MockWebServer()) {
      api.enqueue(page("1", true));
      api.enqueue(page("2", false));
      api.start();
      Outcome result = export(api, protocol(600000, 100000));
      assertThat(result.succeeded()).isTrue();
      assertThat(result.failed()).isFalse();
      assertThat(result.files()).hasSize(1);
      assertThat(Files.readString(result.files().get(0)))
          .contains("player-1", "player-2");
      assertThat(api.getRequestCount()).isEqualTo(2);
    }
  }

  // -- helpers ---------------------------------------------------------------------------------

  private void assertRejected(Outcome result) {
    assertThat(result.succeeded())
        .as("invalid/budget-exceeded HTTP read must never call store.succeed; files=%s, elapsedMs=%s",
            result.files().size(), result.elapsedMillis())
        .isFalse();
    assertThat(result.failed()).isTrue();
    assertThat(result.files()).isEmpty();
  }

  private record Outcome(boolean succeeded, boolean failed, List<Path> files, long elapsedMillis) {}

  private Outcome export(MockWebServer api, HttpPagination protocol) throws Exception {
    DatasetStreamFactory factory = factory(api, protocol);
    DatasetJobStore store = mock(DatasetJobStore.class);
    RoutingJson json = new RoutingJson(new ObjectMapper().findAndRegisterModules());
    DatasetJob job = new DatasetJob();
    job.setId(1L);
    job.setTenantId(7L);
    job.setGameId(1L);
    job.setOwner("boundary-fixture");
    job.setLeaseToken(UUID.randomUUID().toString());
    job.setStartedAt(Instant.now());
    job.setSpecJson(json.write(new ExecutionContract.Spec(1, request(), stamp())));
    // 执行侧预算唯一值源是任务行冻结列（H20-EXPORT-APPROVAL-EXECUTION-BUDGET / R1）：
    // 本夹具只证明读取/发布路径，冻结值与下方 ExecutionLimits 有意取同一上限。
    job.setAllowedMaxRows(10000L);
    job.setAllowedMaxBytes(100000L);
    when(store.claim(1)).thenReturn(job);
    AtomicInteger successes = new AtomicInteger();
    AtomicInteger failures = new AtomicInteger();
    when(store.succeed(eq(1L), anyString(), anyString(), anyString()))
        .thenAnswer(call -> { successes.incrementAndGet(); return true; });
    doAnswer(call -> { failures.incrementAndGet(); return null; })
        .when(store).fail(eq(1L), anyString(), anyString());
    ExecutionLimits limits = new ExecutionLimits(10000, 100000, 10000, 3600);
    ExportArtifacts artifacts = new ExportArtifacts(directory.toString(), 1000000, limits);
    DatasetJobRunner runner = new DatasetJobRunner(store, factory, artifacts,
        mock(ExportPolicy.class), json, mock(AuditService.class));
    long started = System.nanoTime();
    runner.run(1);
    long elapsed = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
    try (var files = Files.list(directory)) {
      return new Outcome(successes.get() > 0, failures.get() > 0, files.toList(), elapsed);
    }
  }

  private DatasetStreamFactory factory(MockWebServer api, HttpPagination protocol) throws Exception {
    DatasetQueryPlanner planner = mock(DatasetQueryPlanner.class);
    DatasetResultMapper mapper = mock(DatasetResultMapper.class);
    DataConnectionService connections = mock(DataConnectionService.class);
    ExecutionPermits permits = mock(ExecutionPermits.class);
    when(permits.acquire()).thenReturn(() -> {});
    ConnectorSessions.Lease lease = mock(ConnectorSessions.Lease.class);
    when(connections.lease(5L)).thenReturn(lease);
    HttpDataSession session = session(api);
    when(lease.session()).thenReturn(session);
    var dataset = new DatasetView(1, 1, "players", "Players", List.of(), 0);
    var physical = new ReadRequest("data.items", "/players", List.of("id", "name"),
        List.of(), List.of(), 200, null, protocol);
    var binding = new BindingView(3, 1, 5L, "binding", "data.items", "/players",
        List.of(), List.of(), List.of(), Distribution.DEDICATED_OBJECT, true, 0, protocol);
    var summary = new PreviewPlan(1, "Players", "HTTP_JSON", "Route", request().context(),
        200, 1000000, 5, 0, "PAGINATED", stamp(), List.of());
    var plan = new DatasetQueryPlanner.Prepared(dataset, physical, binding, summary);
    when(planner.prepare(anyLong(), any())).thenReturn(plan);
    when(mapper.policySnapshot(plan)).thenReturn(Map.of());
    var fields = List.of(new Field("id", ValueType.INTEGER, true), new Field("name", ValueType.STRING, true));
    when(mapper.projectBatch(eq(plan), any(), anyList(), any())).thenAnswer(call ->
        new DatasetResultMapper.ProjectedBatch(fields, call.getArgument(2)));
    return new DatasetStreamFactory(planner, mapper, connections, permits);
  }

  private HttpDataSession session(MockWebServer api) {
    RemoteConnection remote = new RemoteConnection();
    remote.setBaseUrl(api.url("/").toString());
    remote.setAuthType("NONE");
    remote.setEnabled(true);
    RemoteConnectionRepository remotes = mock(RemoteConnectionRepository.class);
    when(remotes.findByTenantIdAndId(7L, 42L)).thenReturn(Optional.of(remote));
    var client = new RemoteHttpClient(WebClient.builder(), 0, 1, 5000, "", true);
    var settings = new ConnectionSettings(ConnectorType.HTTP_JSON, "", null, "", "", "",
        false, false, 42L, 5);
    return new HttpDataSession(settings, 7L, remotes, client, mock(SecretProvider.class));
  }

  private HttpPagination protocol(long duration, long bytes) {
    return new HttpPagination("data.items", "data.has_next", "data.page", "page", "page_size",
        100, 100, 10000, bytes, duration);
  }

  /** Single-row page; {@code exactBytes > 0} pads the row name so the body has exactly that size. */
  private MockResponse page(String echo, boolean next) {
    return page(echo, next, 0);
  }

  private MockResponse page(String echo, boolean next, int exactBytes) {
    String prefix = "{\"data\":{\"items\":[{\"id\":" + echo + ",\"name\":\"player-" + echo;
    String suffix = "\"}],\"page\":" + echo + ",\"has_next\":" + next + "}}";
    int pad = exactBytes - prefix.length() - suffix.length();
    if (exactBytes > 0 && pad < 0) throw new IllegalStateException("fixture target too small");
    return new MockResponse().setHeader("Content-Type", "application/json")
        .setBody(prefix + "x".repeat(Math.max(0, pad)) + suffix);
  }

  private PreviewRequest request() {
    return new PreviewRequest(new Context(null, null, null, null), List.of("id", "name"),
        List.of(), List.of(), 200);
  }

  private ExecutionStamp stamp() {
    return new ExecutionStamp(1, 2, 3, 5L, Map.of());
  }
}
