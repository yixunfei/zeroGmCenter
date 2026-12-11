package com.gmweb.queryexecution;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.*;
import com.gmweb.datasource.ConnectionSettings;
import com.gmweb.datasource.ConnectorSessions;
import com.gmweb.datasource.ConnectorType;
import com.gmweb.datasource.DataConnectionService;
import com.gmweb.datasource.DataContract.Field;
import com.gmweb.datasource.DataContract.HttpOffsetPagination;
import com.gmweb.datasource.DataContract.HttpPagination;
import com.gmweb.datasource.DataContract.ReadRequest;
import com.gmweb.datasource.DataContract.ValueType;
import com.gmweb.datasource.PaginationBudgetFailure;
import com.gmweb.datasource.http.HttpProcessingPause;
import com.gmweb.model.*;
import com.gmweb.repo.*;
import com.gmweb.questions.*;
import com.gmweb.routing.*;
import com.gmweb.routing.RoutingContract.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.*;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.*;
import org.springframework.test.web.servlet.*;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.web.reactive.function.client.WebClient;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;

/**
 * H03-HTTP-FULL-EXPORT: task/API-level admission for exports of registered page/pageSize HTTP
 * reads. Positive cases run the real runner over a scripted paginated stream and prove the
 * published CSV matches the complete read (425 rows across pages, one exact full page, an empty
 * source with a confirmed end). Counter-cases prove that a second-page failure, a registered
 * budget termination, a mid-export field-policy change, an unconfirmed completeness state and a
 * user cancel all fail the job without leaving any downloadable artifact, with recognizable
 * reasons and refunded quota; an unregistered HTTP binding is rejected at submission time.
 * The remote pages themselves are covered by the cursor/factory tests; this class owns the job,
 * artifact and API contract. H03-HTTP-OFFSET (D05 §11 R37–R39) adds the same job/store/artifact
 * chain over the registered offset/limit protocol: a 425-row five-window success with consumed
 * quota and released lease/permit, a third-window failure with refunded quota, and a user cancel
 * during a parked window whose late response is never absorbed.
 */
@SpringBootTest(properties = {"spring.datasource.url=jdbc:h2:mem:dataset-http-export;MODE=MySQL;DB_CLOSE_DELAY=-1", "app.auth.rate-limit=1000",
    "app.data-platform.worker.enabled=false", "app.data-platform.export.max-rows=500", "app.data-platform.export.daily-rows=600", "app.data-platform.export.max-bytes=100000",
    "app.platform.query.approval-approved-ttl-seconds=3600"})
@AutoConfigureMockMvc(print = MockMvcPrint.NONE)
class DatasetHttpExportTest {
  static final Path directory = Path.of("target", "http-export-test-" + UUID.randomUUID()).toAbsolutePath();
  static final HttpPagination PROTOCOL =
      new HttpPagination("data.items", "data.has_next", "data.page", "page", "page_size", 100, 10000, 1000000, 100000000, 600000);
  static final HttpOffsetPagination OFFSET_PROTOCOL =
      new HttpOffsetPagination("data.items", "data.has_next", "data.offset", "offset", "limit", 100, 10000, 1000000, 100000000, 600000);
  @DynamicPropertySource static void properties(DynamicPropertyRegistry registry) { registry.add("app.data-platform.export.directory", directory::toString); }
  @Autowired MockMvc mvc; @Autowired ObjectMapper json; @Autowired JdbcTemplate jdbc;
  @Autowired UserRepository users; @Autowired GameRepository games; @Autowired PasswordEncoder encoder;
  @Autowired DatasetJobRepository jobs; @Autowired DatasetJobRunner runner;
  @Autowired DatasetQuestionRepository questions; @Autowired FieldPolicyRepository policies;
  @MockBean DatasetQueryPlanner planner; @MockBean DatasetStreamFactory factory;
  @Autowired ExportApprovalDecisionService decisions;
  String admin, approver; long game, dataset, question;
  final PreviewRequest definition = new PreviewRequest(new Context(null, null, null, null), List.of("name"), List.of(), List.of(), 20);
  // H20 受理装配强制 Spec 与执行戳 datasetId 一致（真实 planner 不变式）：改为 setup 内按真实 dataset 构造。
  ExecutionStamp stamp;

  @BeforeEach void setup() throws Exception {
    jobs.deleteAll(); jdbc.update("delete from dataset_export_usage");
    admin = login("ADMIN");
    approver = registerUser("ADMIN");
    Game project = new Game(); project.setTenantId(1L); project.setGameKey(UUID.randomUUID().toString()); project.setName("HttpExport"); game = games.save(project).getId();
    dataset = call(post("/api/data-platform/datasets"), new DatasetForm(game, "players", "Players", List.of(new Field("name", ValueType.STRING, false)), 0), admin, 200).path("id").asLong();
    stamp = new ExecutionStamp(dataset, 1, 1, 1, Map.of("dataset", 0L));
    when(planner.prepare(eq(dataset), any())).thenReturn(registeredPlan());
    question = call(post("/api/data-platform/questions"), new QuestionContract.Form("Players", "", dataset, definition, QuestionContract.Visibility.PRIVATE, null, 0), admin, 200).path("id").asLong();
  }

  @AfterEach void cleanup() throws Exception { policies.deleteAll(); }

  @Test void unregisteredHttpApiIsRejectedAtExportSubmissionWithoutAnyJob() throws Exception {
    when(planner.prepare(eq(dataset), any())).thenReturn(unregisteredPlan());
    var request = post("/api/data-platform/questions/" + question + "/exports")
        .header("Authorization", "Bearer " + admin)
        .contentType(MediaType.APPLICATION_JSON)
        .content(json.writeValueAsBytes(Map.of("version", 0, "requestKey", UUID.randomUUID().toString())));
    var response = mvc.perform(request).andReturn().getResponse();
    assertThat(response.getStatus()).isEqualTo(400);
    assertThat(response.getContentAsString(StandardCharsets.UTF_8)).contains("未登记完整分页协议").contains("完整导出");
    assertThat(jobs.count()).isZero();
  }

  @Test void registeredHttpPaginationExportsAll425RowsAndTheFileMatchesTheCompleteRead() throws Exception {
    AtomicInteger offset = new AtomicInteger();
    AtomicInteger call = new AtomicInteger();
    DatasetStream stream = mock(DatasetStream.class);
    when(stream.confirmedComplete()).thenReturn(true);
    when(stream.next(anyInt(), anyLong())).thenAnswer(read -> {
      int batchIndex = call.incrementAndGet();
      return batch(offset, sizes(batchIndex), batchIndex < 3); // 200 + 200 + 25, then the confirmed end
    });
    when(factory.open(eq(dataset), any(), any(), any())).thenAnswer(invocation -> { invocation.<Runnable>getArgument(3).run(); return stream; });
    long id = submit();
    runner.run(id);
    DatasetJob job = jobs.findById(id).orElseThrow();
    assertThat(job.getStatus()).isEqualTo("SUCCEEDED");
    assertThat(job.getRowCount()).isEqualTo(425);
    assertThat(offset.get()).isEqualTo(425); // the stream delivered exactly the complete read
    List<String> lines = Files.readAllLines(directory.resolve(job.getArtifactKey()), StandardCharsets.UTF_8);
    assertThat(lines).hasSize(426);
    assertThat(lines.get(0)).endsWith("\"name\"");
    for (int index = 1; index <= 425; index++) assertThat(lines.get(index)).isEqualTo("\"player-" + index + "\"");
    var pending = mvc.perform(get("/api/data-platform/jobs/" + id + "/content").header("Authorization", "Bearer " + admin)).andReturn();
    pending.getAsyncResult(10000);
    var downloaded = mvc.perform(asyncDispatch(pending)).andReturn().getResponse();
    assertThat(downloaded.getStatus()).isEqualTo(200);
    assertThat(downloaded.getContentAsByteArray()).hasSize((int) job.getByteCount());
  }

  @Test void exactlyOneFullPageWithAConfirmedEndSucceeds() throws Exception {
    AtomicInteger offset = new AtomicInteger();
    DatasetStream stream = mock(DatasetStream.class);
    when(stream.confirmedComplete()).thenReturn(true);
    when(stream.next(anyInt(), anyLong())).thenAnswer(read -> batch(offset, 200, false));
    when(factory.open(eq(dataset), any(), any(), any())).thenAnswer(invocation -> { invocation.<Runnable>getArgument(3).run(); return stream; });
    long id = submit(); runner.run(id);
    DatasetJob job = jobs.findById(id).orElseThrow();
    assertThat(job.getStatus()).isEqualTo("SUCCEEDED");
    assertThat(job.getRowCount()).isEqualTo(200);
    List<String> lines = Files.readAllLines(directory.resolve(job.getArtifactKey()), StandardCharsets.UTF_8);
    assertThat(lines).hasSize(201); // header plus exactly the one full page
  }

  @Test void emptySourceWithConfirmedEndExportsAHeaderOnlyFile() throws Exception {
    DatasetStream stream = mock(DatasetStream.class);
    when(stream.confirmedComplete()).thenReturn(true);
    when(stream.next(anyInt(), anyLong()))
        .thenReturn(new DatasetStream.Batch(List.of(new Field("name", ValueType.STRING, true)), List.of(), false, "HTTP 逐页分页读取"));
    when(factory.open(eq(dataset), any(), any(), any())).thenAnswer(invocation -> { invocation.<Runnable>getArgument(3).run(); return stream; });
    long id = submit(); runner.run(id);
    DatasetJob job = jobs.findById(id).orElseThrow();
    assertThat(job.getStatus()).isEqualTo("SUCCEEDED");
    assertThat(job.getRowCount()).isZero();
    String content = Files.readString(directory.resolve(job.getArtifactKey()), StandardCharsets.UTF_8);
    assertThat(content).isEqualTo("\ufeff\"name\"\r\n"); // header only, no fabricated rows
  }

  @Test void jsonFormatPublishesJsonArtifactAndDownloadsWithJsonContract() throws Exception {
    DatasetStream stream = mock(DatasetStream.class);
    when(stream.confirmedComplete()).thenReturn(true);
    when(stream.next(anyInt(), anyLong()))
        .thenReturn(new DatasetStream.Batch(
            List.of(new Field("name", ValueType.STRING, true)),
            List.of(Map.of("name", "Ada")),
            false,
            "HTTP 逐页分页读取"));
    when(factory.open(eq(dataset), any(), any(), any())).thenAnswer(invocation -> { invocation.<Runnable>getArgument(3).run(); return stream; });
    long id = submit(UUID.randomUUID().toString(), "JSON");
    runner.run(id);
    DatasetJob job = jobs.findById(id).orElseThrow();
    assertThat(job.getStatus()).isEqualTo("SUCCEEDED");
    assertThat(job.getArtifactKey()).endsWith(".json");
    byte[] bytes = Files.readAllBytes(directory.resolve(job.getArtifactKey()));
    assertThat(new String(bytes, StandardCharsets.UTF_8)).isEqualTo("[\n{\"name\":\"Ada\"}\n]\n");
    assertThat(job.getByteCount()).isEqualTo(bytes.length);
    var pending = mvc.perform(get("/api/data-platform/jobs/" + id + "/content").header("Authorization", "Bearer " + admin)).andReturn();
    pending.getAsyncResult(10000);
    var downloaded = mvc.perform(asyncDispatch(pending)).andReturn().getResponse();
    assertThat(downloaded.getStatus()).isEqualTo(200);
    assertThat(downloaded.getContentType()).isEqualTo("application/json; charset=utf-8");
    assertThat(downloaded.getHeader("Content-Disposition"))
        .isEqualTo("attachment; filename=\"dataset-export-" + id + ".json\"");
    assertThat(downloaded.getContentAsByteArray()).isEqualTo(bytes);
  }

  @Test void secondPageFailureFailsTheJobWithoutPublishingAnyArtifact() throws Exception {
    AtomicInteger offset = new AtomicInteger(); AtomicInteger call = new AtomicInteger();
    DatasetStream stream = mock(DatasetStream.class);
    when(stream.confirmedComplete()).thenReturn(false);
    when(stream.next(anyInt(), anyLong())).thenAnswer(read -> {
      if (call.incrementAndGet() >= 2) throw new IllegalArgumentException("API 页面请求失败（网络或服务错误）");
      return batch(offset, 200, true);
    });
    when(factory.open(eq(dataset), any(), any(), any())).thenAnswer(invocation -> { invocation.<Runnable>getArgument(3).run(); return stream; });
    long id = submit(); runner.run(id);
    DatasetJob job = jobs.findById(id).orElseThrow();
    assertThat(job.getStatus()).isEqualTo("FAILED");
    assertThat(job.getFailure()).contains("网络或服务错误");
    assertThat(job.getArtifactKey()).isNull();
    assertThat(usage()).as("delivered rows are refunded on failure").isZero();
    assertThat(jobFiles(id)).isEmpty();
  }

  @Test void registeredBudgetFailureKeepsItsTrustedReasonAndPublishesNothing() throws Exception {
    AtomicInteger offset = new AtomicInteger(); AtomicInteger call = new AtomicInteger();
    DatasetStream stream = mock(DatasetStream.class);
    when(stream.confirmedComplete()).thenReturn(false);
    when(stream.next(anyInt(), anyLong())).thenAnswer(read -> {
      if (call.incrementAndGet() >= 2) throw new PaginationBudgetFailure("超过总字节数预算，连续读取终止；可调整登记预算或缩小范围后重试");
      return batch(offset, 200, true);
    });
    when(factory.open(eq(dataset), any(), any(), any())).thenAnswer(invocation -> { invocation.<Runnable>getArgument(3).run(); return stream; });
    long id = submit(); runner.run(id);
    DatasetJob job = jobs.findById(id).orElseThrow();
    assertThat(job.getStatus()).isEqualTo("FAILED");
    assertThat(job.getFailure()).contains("超过总字节数预算").contains("调整登记");
    assertThat(job.getArtifactKey()).isNull();
    assertThat(usage()).isZero();
    assertThat(jobFiles(id)).isEmpty();
  }

  @Test void fieldPolicyChangeMidExportFailsTheJobWithoutPublishing() throws Exception {
    AtomicInteger offset = new AtomicInteger(); AtomicInteger call = new AtomicInteger();
    AtomicReference<Runnable> guardRef = new AtomicReference<>();
    DatasetStream stream = mock(DatasetStream.class);
    when(stream.confirmedComplete()).thenReturn(true);
    when(stream.next(anyInt(), anyLong())).thenAnswer(read -> {
      if (call.incrementAndGet() >= 2) {
        FieldPolicy policy = new FieldPolicy(); policy.setTenantId(1L); policy.setResourceKind("dataset:" + dataset); policy.setFieldName("name"); policy.setMasked(true); policies.saveAndFlush(policy);
      }
      guardRef.get().run(); // the per-batch policy review, exactly like the real stream
      return batch(offset, 200, true);
    });
    when(factory.open(eq(dataset), any(), any(), any())).thenAnswer(invocation -> { guardRef.set(invocation.getArgument(3)); guardRef.get().run(); return stream; });
    long id = submit(); runner.run(id);
    DatasetJob job = jobs.findById(id).orElseThrow();
    assertThat(job.getStatus()).isEqualTo("FAILED");
    assertThat(job.getFailure()).contains("脱敏策略已变化");
    assertThat(job.getArtifactKey()).isNull();
    assertThat(usage()).isZero();
    assertThat(jobFiles(id)).isEmpty();
  }

  /** The runner gate: a terminal batch without the cursor completeness proof must not publish. */
  @Test void unconfirmedCompletenessRefusesToPublishTheFile() throws Exception {
    AtomicInteger offset = new AtomicInteger();
    DatasetStream stream = mock(DatasetStream.class);
    when(stream.confirmedComplete()).thenReturn(false); // e.g. a cursor whose end was never marked
    when(stream.next(anyInt(), anyLong())).thenAnswer(read -> batch(offset, 425, false));
    when(factory.open(eq(dataset), any(), any(), any())).thenAnswer(invocation -> { invocation.<Runnable>getArgument(3).run(); return stream; });
    long id = submit(); runner.run(id);
    DatasetJob job = jobs.findById(id).orElseThrow();
    assertThat(job.getStatus()).isEqualTo("FAILED");
    assertThat(job.getFailure()).contains("完整性确认");
    assertThat(job.getArtifactKey()).isNull();
    assertThat(jobFiles(id)).isEmpty();
  }

  @Test void cancelDuringABlockedPageReadLeavesNoArtifactAndNoQuota() throws Exception {
    CountDownLatch started = new CountDownLatch(1);
    CountDownLatch release = new CountDownLatch(1);
    DatasetStream stream = mock(DatasetStream.class);
    when(stream.confirmedComplete()).thenReturn(false);
    when(stream.next(anyInt(), anyLong())).thenAnswer(read -> {
      started.countDown();
      if (!release.await(10, TimeUnit.SECONDS)) throw new IllegalStateException("测试等待超时");
      throw new IllegalStateException("查询已取消");
    });
    doAnswer(inv -> { release.countDown(); return null; }).when(stream).close();
    when(factory.open(eq(dataset), any(), any(), any())).thenAnswer(invocation -> { invocation.<Runnable>getArgument(3).run(); return stream; });
    long id = submit();
    Thread worker = new Thread(() -> runner.run(id));
    worker.start();
    assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();
    awaitStatus(id, "RUNNING");
    call(post("/api/data-platform/jobs/" + id + "/cancel"), null, admin, 200);
    worker.join(10000);
    assertThat(worker.isAlive()).as("the blocked reader must be freed by the cancel").isFalse();
    DatasetJob job = jobs.findById(id).orElseThrow();
    assertThat(job.getStatus()).isEqualTo("CANCELLED");
    assertThat(job.getArtifactKey()).isNull();
    assertThat(usage()).isZero();
    assertThat(jobFiles(id)).isEmpty();
  }

  // -- H03-HTTP-FULL-EXPORT D02: the three V01 counterexamples through the real cursor/stream/ --
  // -- runner/store/artifact chain (only the planner/mapper/lease stay isolated mocks),        --
  // -- proving FAILED status, download refusal, temp-file cleanup and quota refund.            --

  @Test void durationBudgetCrossedByTheRealChainFailsTheJobWithoutArtifact() throws Exception {
    try (com.gmweb.datasource.http.MockPageApi api = new com.gmweb.datasource.http.MockPageApi(script -> {
      script.totalRows = 150;
      script.delayOnPage = 2;
      script.delayOnPageMs = 1200; // the final page crosses the registered 1000ms budget
    })) {
      var protocol = new HttpPagination("data.items", "data.has_next", "data.page", "page", "page_size", 100, 100, 10000, 100000000, 1000);
      DatasetStreamFactory chain = realChain(api, protocol);
      when(factory.open(eq(dataset), any(), any(), any()))
          .thenAnswer(invocation -> { invocation.<Runnable>getArgument(3).run(); return chain.open(dataset, definition, stamp, invocation.getArgument(3)); });
      long id = submit(); runner.run(id);
      DatasetJob job = jobs.findById(id).orElseThrow();
      assertThat(job.getStatus()).isEqualTo("FAILED");
      assertThat(job.getFailure()).contains("超过总耗时预算");
      assertThat(job.getArtifactKey()).isNull();
      assertThat(usage()).as("delivered rows are refunded on failure").isZero();
      assertThat(jobFiles(id)).isEmpty();
      assertThat(downloadStatus(id)).as("a failed job is never downloadable").isNotEqualTo(200);
    }
  }

  @Test void oversizedErrorResponseBodyOnTheRealChainFailsTheJobWithoutRetry() throws Exception {
    try (com.gmweb.datasource.http.MockPageApi api = new com.gmweb.datasource.http.MockPageApi(script -> {
      script.totalRows = 150;
      script.rateLimitOnPage = 2;
      script.rateLimitTimes = 99;
      script.retryAfter = "0";
      script.errorBodyBytes = 2048; // the 429 body alone exceeds the 1024-byte budget
    })) {
      // pageSize 20 keeps page 1 (~550 bytes) inside the 1024-byte budget, so the oversized 429
      // on page 2 is what crosses the line: no retry may follow it
      var protocol = new HttpPagination("data.items", "data.has_next", "data.page", "page", "page_size", 20, 100, 10000, 1024, 600000);
      DatasetStreamFactory chain = realChain(api, protocol);
      when(factory.open(eq(dataset), any(), any(), any()))
          .thenAnswer(invocation -> { invocation.<Runnable>getArgument(3).run(); return chain.open(dataset, definition, stamp, invocation.getArgument(3)); });
      long id = submit(); runner.run(id);
      DatasetJob job = jobs.findById(id).orElseThrow();
      assertThat(job.getStatus()).isEqualTo("FAILED");
      assertThat(job.getFailure()).contains("超过总字节数预算");
      assertThat(job.getArtifactKey()).isNull();
      assertThat(usage()).isZero();
      assertThat(jobFiles(id)).isEmpty();
      assertThat(api.requestsForPage(2)).as("no retry once the budget is exceeded").isEqualTo(1);
    }
  }

  @Test void nonIntegerPageEchoOnTheRealChainFailsTheJob() throws Exception {
    try (com.gmweb.datasource.http.MockPageApi api = new com.gmweb.datasource.http.MockPageApi(script -> {
      script.totalRows = 1;
      script.echoOverride = "1.5"; // survives intValue narrowing on the unfixed implementation
    })) {
      DatasetStreamFactory chain = realChain(api, PROTOCOL);
      when(factory.open(eq(dataset), any(), any(), any()))
          .thenAnswer(invocation -> { invocation.<Runnable>getArgument(3).run(); return chain.open(dataset, definition, stamp, invocation.getArgument(3)); });
      long id = submit(); runner.run(id);
      DatasetJob job = jobs.findById(id).orElseThrow();
      assertThat(job.getStatus()).isEqualTo("FAILED");
      assertThat(job.getArtifactKey()).isNull();
      assertThat(usage()).isZero();
      assertThat(jobFiles(id)).isEmpty();
      assertThat(downloadStatus(id)).isNotEqualTo(200);
    }
  }

  /**
   * H03-EXPORT-ECHO-01 (D03) through the real job/store chain: a high-precision neighbour of the
   * requested page — rounded to 1.0 by the default JSON parse — must fail the job as FAILED, with
   * no downloadable artifact, cleaned temp files and refunded quota.
   */
  @Test void highPrecisionPageEchoOnTheRealChainFailsTheJobWithoutArtifact() throws Exception {
    try (com.gmweb.datasource.http.MockPageApi api = new com.gmweb.datasource.http.MockPageApi(script -> {
      script.totalRows = 1;
      script.echoOverride = "1.0000000000000001"; // exactly the V02 review counterexample
    })) {
      DatasetStreamFactory chain = realChain(api, PROTOCOL);
      when(factory.open(eq(dataset), any(), any(), any()))
          .thenAnswer(invocation -> { invocation.<Runnable>getArgument(3).run(); return chain.open(dataset, definition, stamp, invocation.getArgument(3)); });
      long id = submit(); runner.run(id);
      DatasetJob job = jobs.findById(id).orElseThrow();
      assertThat(job.getStatus()).isEqualTo("FAILED");
      assertThat(job.getArtifactKey()).isNull();
      assertThat(usage()).as("delivered rows are refunded on failure").isZero();
      assertThat(jobFiles(id)).isEmpty();
      assertThat(downloadStatus(id)).as("a failed job is never downloadable").isNotEqualTo(200);
    }
  }

  /**
   * H03-EXPORT-DURATION-01 (D03) through the real job/store chain: the final page's response
   * arrives inside the budget but its processing crosses the shared deadline — the job fails
   * with the trusted budget reason and never publishes.
   */
  @Test void processingDeadlineCrossingOnTheRealChainFailsTheJobWithoutArtifact() throws Exception {
    try (com.gmweb.datasource.http.MockPageApi api = new com.gmweb.datasource.http.MockPageApi(script -> script.totalRows = 150);
        HttpProcessingPause pause = HttpProcessingPause.onEndMarkerResolution(2, "data.has_next", 1500)) {
      var protocol = new HttpPagination("data.items", "data.has_next", "data.page", "page", "page_size", 100, 100, 10000, 100000000, 1000);
      DatasetStreamFactory chain = realChain(api, protocol);
      when(factory.open(eq(dataset), any(), any(), any()))
          .thenAnswer(invocation -> { invocation.<Runnable>getArgument(3).run(); return chain.open(dataset, definition, stamp, invocation.getArgument(3)); });
      long id = submit(); runner.run(id);
      DatasetJob job = jobs.findById(id).orElseThrow();
      assertThat(job.getStatus()).isEqualTo("FAILED");
      assertThat(job.getFailure()).contains("超过总耗时预算");
      assertThat(job.getArtifactKey()).isNull();
      assertThat(usage()).isZero();
      assertThat(jobFiles(id)).isEmpty();
      assertThat(downloadStatus(id)).isNotEqualTo(200);
    }
  }

  // -- H03-HTTP-OFFSET (D05 §11 R37–R39): the same real job/store/artifact chain over the     --
  // -- offset/limit protocol; only the planner/mapper/lease stay isolated mocks.                --

  /**
   * R37: a registered offset/limit export drains 425 rows across the five registered windows
   * (offset 0…400, fixed limit 100), every window carries the credentials, no server-provided URL
   * is ever requested, the published CSV matches the complete read, the consumed quota stays
   * consumed, and the lease and the execution permit are both released.
   */
  @Test void registeredOffsetPaginationExportsAll425RowsAcrossFiveWindowsAndTheFileMatches() throws Exception {
    try (com.gmweb.datasource.http.MockOffsetApi api = new com.gmweb.datasource.http.MockOffsetApi(script -> {
      script.totalRows = 425;
      script.limit = 100;
    })) {
      OffsetChain chain = realOffsetChain(api, OFFSET_PROTOCOL);
      when(factory.open(eq(dataset), any(), any(), any()))
          .thenAnswer(invocation -> { invocation.<Runnable>getArgument(3).run(); return chain.factory().open(dataset, definition, stamp, invocation.getArgument(3)); });
      long id = submit(); runner.run(id);
      DatasetJob job = jobs.findById(id).orElseThrow();
      assertThat(job.getStatus()).isEqualTo("SUCCEEDED");
      assertThat(job.getRowCount()).isEqualTo(425);
      assertThat(job.getConsistency()).contains("offset");
      for (long offset = 0; offset <= 400; offset += 100)
        assertThat(api.requestsForOffset(offset)).as("exactly one request per registered window %d", offset).isEqualTo(1);
      assertThat(api.paths()).allMatch(path -> path.startsWith("/players?offset=")); // built from the registration only
      assertThat(api.authorizations()).allMatch("Bearer fixture-token"::equals);
      List<String> lines = Files.readAllLines(directory.resolve(job.getArtifactKey()), StandardCharsets.UTF_8);
      assertThat(lines).hasSize(426);
      assertThat(lines.get(0)).endsWith("\"name\"");
      for (int index = 1; index <= 425; index++) assertThat(lines.get(index)).isEqualTo("\"player-" + index + "\"");
      assertThat(usage()).as("successful rows stay consumed (R39 success side)").isEqualTo(425);
      assertThat(chain.permitReleased().get()).as("the execution permit is released after success").isTrue();
      assertThat(chain.leaseClosed().get()).as("the connector lease is closed after success").isTrue();
      var pending = mvc.perform(get("/api/data-platform/jobs/" + id + "/content").header("Authorization", "Bearer " + admin)).andReturn();
      pending.getAsyncResult(10000);
      var downloaded = mvc.perform(asyncDispatch(pending)).andReturn().getResponse();
      assertThat(downloaded.getStatus()).isEqualTo(200);
      assertThat(downloaded.getContentAsByteArray()).hasSize((int) job.getByteCount());
    }
  }

  /**
   * R38a + R39(ii): window 5 fails persistently after two full batches were already delivered —
   * the job fails with the masked connection reason, no artifact is published, the temp files are
   * cleaned, the mid-read ledger is observed non-zero before the terminal state and fully refunded
   * after it, the download is refused and the lease/permit are still released.
   */
  @Test void lateWindowFailureOnTheRealOffsetChainRefundsTheDeliveredRowsAndReleasesEverything() throws Exception {
    try (com.gmweb.datasource.http.MockOffsetApi api = new com.gmweb.datasource.http.MockOffsetApi(script -> {
      script.totalRows = 425;
      script.limit = 100;
      script.failOnOffset = 400; // window 5 fails: first send + two bounded 5xx retries
      script.failStatus = 500;
    })) {
      OffsetChain chain = realOffsetChain(api, OFFSET_PROTOCOL);
      when(factory.open(eq(dataset), any(), any(), any()))
          .thenAnswer(invocation -> { invocation.<Runnable>getArgument(3).run(); return chain.factory().open(dataset, definition, stamp, invocation.getArgument(3)); });
      long id = submit();
      Thread worker = new Thread(() -> {
        try { runner.run(id); } catch (Exception ignored) {}
      });
      worker.start();
      long reservedMidRead = awaitReservedRows(); // the real ledger records the delivered batches
      worker.join(15000);
      assertThat(worker.isAlive()).isFalse();
      DatasetJob job = jobs.findById(id).orElseThrow();
      assertThat(job.getStatus()).isEqualTo("FAILED");
      // through the real cursor the driver detail stays masked by the safe connection message
      assertThat(job.getFailure()).contains("连接或读取失败");
      assertThat(job.getArtifactKey()).isNull();
      assertThat(reservedMidRead).as("R39(ii): the mid-read ledger held the delivered rows").isEqualTo(200);
      assertThat(usage()).as("R39(ii): the terminal failure refunds them to zero").isZero();
      assertThat(jobFiles(id)).isEmpty();
      assertThat(downloadStatus(id)).isNotEqualTo(200);
      assertThat(api.requestsForOffset(0)).isEqualTo(1); // the four healthy windows were read
      assertThat(api.requestsForOffset(100)).isEqualTo(1);
      assertThat(api.requestsForOffset(200)).isEqualTo(1);
      assertThat(api.requestsForOffset(300)).isEqualTo(1);
      assertThat(api.requestsForOffset(400)).as("first send plus the two bounded 5xx retries").isEqualTo(3);
      assertThat(chain.permitReleased().get()).isTrue();
      assertThat(chain.leaseClosed().get()).isTrue();
    }
  }

  /**
   * R38c + R39: the user cancels while the fourth offset window is parked on the server, after two
   * full batches were already delivered and reserved; the in-flight subscription is cancelled, the
   * late response is never absorbed, no fifth window is ever requested, the job ends CANCELLED
   * with the mid-read ledger refunded to zero, no artifact, no temp files, a refused download and
   * a released lease/permit.
   */
  @Test void userCancelDuringABlockedOffsetWindowIgnoresTheLateResponseAndLeavesNoArtifact() throws Exception {
    try (com.gmweb.datasource.http.MockOffsetApi api = new com.gmweb.datasource.http.MockOffsetApi(script -> {
      script.totalRows = 425;
      script.limit = 100;
      script.delayOnOffset = 300; // park window 4 after two delivered batches; its response is late
      script.delayOnOffsetMs = 4000;
    })) {
      OffsetChain chain = realOffsetChain(api, OFFSET_PROTOCOL);
      when(factory.open(eq(dataset), any(), any(), any()))
          .thenAnswer(invocation -> { invocation.<Runnable>getArgument(3).run(); return chain.factory().open(dataset, definition, stamp, invocation.getArgument(3)); });
      long id = submit();
      Thread worker = new Thread(() -> {
        try { runner.run(id); } catch (Exception ignored) {}
      });
      worker.start();
      awaitWindowRequest(api, 300); // window 4 is in flight: two batches already delivered
      awaitStatus(id, "RUNNING");
      assertThat(usage()).as("R39: the mid-read ledger holds the delivered rows before the cancel").isEqualTo(200);
      call(post("/api/data-platform/jobs/" + id + "/cancel"), null, admin, 200);
      worker.join(10000);
      assertThat(worker.isAlive()).as("the blocked offset reader must be freed by the cancel").isFalse();
      DatasetJob job = jobs.findById(id).orElseThrow();
      assertThat(job.getStatus()).isEqualTo("CANCELLED");
      assertThat(job.getArtifactKey()).isNull();
      assertThat(usage()).as("cancel refunds the reserved rows to zero").isZero();
      assertThat(jobFiles(id)).isEmpty();
      assertThat(downloadStatus(id)).isNotEqualTo(200);
      assertThat(api.requestsForOffset(100)).isEqualTo(1);
      assertThat(api.requestsForOffset(300)).isEqualTo(1); // the parked window was requested once
      assertThat(api.requestsForOffset(400)).as("no window after the cancelled one").isZero();
      assertThat(chain.permitReleased().get()).as("the execution permit is released on cancel").isTrue();
      assertThat(chain.leaseClosed().get()).as("the connector lease is closed on cancel").isTrue();
      api.awaitQuiesce(10000); // let the parked late response finish before the server closes
    }
  }

  /** A real DatasetStreamFactory over a real HttpDataSession/cursor; planner stays the shared mock. */
  private DatasetStreamFactory realChain(com.gmweb.datasource.http.MockPageApi api, HttpPagination protocol) throws Exception {
    DatasetResultMapper mapper = mock(DatasetResultMapper.class);
    DataConnectionService connections = mock(DataConnectionService.class);
    ExecutionPermits permits = mock(ExecutionPermits.class);
    when(permits.acquire()).thenReturn(() -> {});
    ConnectorSessions.Lease lease = mock(ConnectorSessions.Lease.class);
    when(connections.lease(5L)).thenReturn(lease);
    // build the session before stubbing: nested when() inside thenReturn() is unfinished stubbing
    var session = com.gmweb.datasource.http.HttpSessionFixtures.realHttpSession(api);
    when(lease.session()).thenReturn(session);
    var datasetView = planDatasetView();
    var physical = new ReadRequest("data.items", "/players", List.of("name"), List.of(), List.of(), 20, null, protocol);
    var binding = new BindingView(3, 1, 5L, "binding", "data.items", "/players",
        List.of(), List.of(), List.of(), Distribution.DEDICATED_OBJECT, true, 0, protocol);
    var plan = new DatasetQueryPlanner.Prepared(datasetView, physical, binding,
        new PreviewPlan((int) dataset, "Players", "HTTP_JSON", "Route", definition.context(), 20, 1000000, 5, 0, "PAGINATED", stamp, List.of()));
    when(planner.prepare(anyLong(), any())).thenReturn(plan);
    stubStreamProjection(mapper, plan);
    return new DatasetStreamFactory(planner, mapper, connections, permits);
  }

  /** The offset real chain plus observable cleanup probes for the lease and the execution permit. */
  private record OffsetChain(DatasetStreamFactory factory, AtomicBoolean permitReleased, AtomicBoolean leaseClosed) {}

  // -- H03-HTTP-CURSOR (R1): the same real job/store/artifact chain over the cursor-token   --
  // -- protocol; only the planner/mapper/lease stay isolated mocks.                          --

  static final com.gmweb.datasource.DataContract.HttpCursorPagination CURSOR_PROTOCOL =
      new com.gmweb.datasource.DataContract.HttpCursorPagination("data.items", "data.has_next", "data.next_cursor",
          "cursor", null, 100, 10000, 1000000, 100000000, 600000);

  /** The cursor twin of {@link #realChain}; also returns the cleanup probes. */
  private OffsetChain realCursorChain(com.gmweb.datasource.http.MockCursorApi api, com.gmweb.datasource.DataContract.HttpCursorPagination protocol) throws Exception {
    DatasetResultMapper mapper = mock(DatasetResultMapper.class);
    DataConnectionService connections = mock(DataConnectionService.class);
    ExecutionPermits permits = mock(ExecutionPermits.class);
    AtomicBoolean permitReleased = new AtomicBoolean();
    when(permits.acquire()).thenReturn(() -> permitReleased.set(true));
    ConnectorSessions.Lease lease = mock(ConnectorSessions.Lease.class);
    AtomicBoolean leaseClosed = new AtomicBoolean();
    doAnswer(invocation -> { leaseClosed.set(true); return null; }).when(lease).close();
    when(connections.lease(5L)).thenReturn(lease);
    // build the session before stubbing: nested when() inside thenReturn() is unfinished stubbing
    var session = com.gmweb.datasource.http.HttpSessionFixtures.realHttpSession(api);
    when(lease.session()).thenReturn(session);
    var datasetView = planDatasetView();
    var physical = new ReadRequest("data.items", "/players", List.of("name"), List.of(), List.of(), 20, null, null, null, protocol);
    var binding = new BindingView(3, 1, 5L, "binding", "data.items", "/players",
        List.of(), List.of(), List.of(), Distribution.DEDICATED_OBJECT, true, 0, null, null, protocol);
    var plan = new DatasetQueryPlanner.Prepared(datasetView, physical, binding,
        new PreviewPlan((int) dataset, "Players", "HTTP_JSON", "Route", definition.context(), 20, 1000000, 5, 0, "PAGINATED", stamp, List.of()));
    when(planner.prepare(anyLong(), any())).thenReturn(plan);
    stubStreamProjection(mapper, plan);
    return new OffsetChain(new DatasetStreamFactory(planner, mapper, connections, permits), permitReleased, leaseClosed);
  }

  /**
   * A registered cursor export drains 425 rows across the five cursor pages, the published CSV
   * matches the complete read, the consumed quota stays consumed, and the lease/permit release.
   */
  @Test void registeredCursorPaginationExportsAll425RowsAcrossFivePagesAndTheFileMatches() throws Exception {
    try (com.gmweb.datasource.http.MockCursorApi api = new com.gmweb.datasource.http.MockCursorApi(script -> {})) {
      OffsetChain chain = realCursorChain(api, CURSOR_PROTOCOL);
      when(factory.open(eq(dataset), any(), any(), any()))
          .thenAnswer(invocation -> { invocation.<Runnable>getArgument(3).run(); return chain.factory().open(dataset, definition, stamp, invocation.getArgument(3)); });
      long id = submit(); runner.run(id);
      DatasetJob job = jobs.findById(id).orElseThrow();
      assertThat(job.getStatus()).isEqualTo("SUCCEEDED");
      assertThat(job.getRowCount()).isEqualTo(425);
      assertThat(job.getConsistency()).contains("游标");
      assertThat(api.paths()).hasSize(5).allMatch(path -> path.equals("/players") || path.startsWith("/players?cursor=cur-"));
      assertThat(api.authorizations()).allMatch("Bearer fixture-token"::equals);
      List<String> lines = Files.readAllLines(directory.resolve(job.getArtifactKey()), StandardCharsets.UTF_8);
      assertThat(lines).hasSize(426);
      assertThat(lines.get(0)).endsWith("\"name\"");
      for (int index = 1; index <= 425; index++) assertThat(lines.get(index)).isEqualTo("\"player-" + index + "\"");
      assertThat(usage()).as("successful rows stay consumed").isEqualTo(425);
      assertThat(chain.permitReleased().get()).as("the execution permit is released after success").isTrue();
      assertThat(chain.leaseClosed().get()).as("the connector lease is closed after success").isTrue();
    }
  }

  /**
   * A fifth-page persistent failure after two delivered batches: the job fails with the masked
   * connection reason, no artifact, the mid-read ledger is refunded, and lease/permit release.
   */
  @Test void lateCursorPageFailureOnTheRealChainRefundsTheDeliveredRowsAndReleasesEverything() throws Exception {
    try (com.gmweb.datasource.http.MockCursorApi api = new com.gmweb.datasource.http.MockCursorApi(script -> {
      script.failOnPage = 5; // page 5 fails: first send + two bounded 5xx retries
      script.failStatus = 500;
    })) {
      OffsetChain chain = realCursorChain(api, CURSOR_PROTOCOL);
      when(factory.open(eq(dataset), any(), any(), any()))
          .thenAnswer(invocation -> { invocation.<Runnable>getArgument(3).run(); return chain.factory().open(dataset, definition, stamp, invocation.getArgument(3)); });
      long id = submit();
      Thread worker = new Thread(() -> {
        try { runner.run(id); } catch (Exception ignored) {}
      });
      worker.start();
      long reservedMidRead = awaitReservedRows(); // the real ledger records the delivered batches
      worker.join(15000);
      assertThat(worker.isAlive()).isFalse();
      DatasetJob job = jobs.findById(id).orElseThrow();
      assertThat(job.getStatus()).isEqualTo("FAILED");
      assertThat(job.getFailure()).contains("连接或读取失败");
      assertThat(job.getArtifactKey()).isNull();
      assertThat(reservedMidRead).as("the mid-read ledger held the delivered rows").isEqualTo(200);
      assertThat(usage()).as("the terminal failure refunds them to zero").isZero();
      assertThat(jobFiles(id)).isEmpty();
      assertThat(downloadStatus(id)).isNotEqualTo(200);
      assertThat(api.requestsForCursor("cur-4")).as("first send plus the two bounded 5xx retries").isEqualTo(3);
      assertThat(api.requestsForCursor("cur-5")).isZero(); // the page after the failed one never leaves
      assertThat(chain.permitReleased().get()).isTrue();
      assertThat(chain.leaseClosed().get()).isTrue();
    }
  }

  /**
   * A user cancel while the fifth cursor page is parked on the server, after two delivered
   * batches. The page-5 server response is parked on an entered/release gate (H03-CURSOR-TIMING-01
   * R2): the cancel is only issued after the page's arrival is observed, the local reader is
   * verified freed and the job CANCELLED while the remote response is still held; only then is
   * the late response released and proven to win nothing — never absorbed, no sixth page, no
   * artifact, ledger refunded, download refused, lease/permit released. The gate ordering
   * replaces the former fixed 4s delay and request-count polling.
   */
  @Test void userCancelDuringABlockedCursorPageIgnoresTheLateResponseAndLeavesNoArtifact() throws Exception {
    com.gmweb.datasource.http.PageGate gate = new com.gmweb.datasource.http.PageGate();
    try (com.gmweb.datasource.http.MockCursorApi api = new com.gmweb.datasource.http.MockCursorApi(script -> {
      script.gateOnPage = 5; // park page 5 after two delivered batches; its response is late
      script.gate = gate;
    })) {
      OffsetChain chain = realCursorChain(api, CURSOR_PROTOCOL);
      when(factory.open(eq(dataset), any(), any(), any()))
          .thenAnswer(invocation -> { invocation.<Runnable>getArgument(3).run(); return chain.factory().open(dataset, definition, stamp, invocation.getArgument(3)); });
      long id = submit();
      Thread worker = new Thread(() -> {
        try { runner.run(id); } catch (Exception ignored) {}
      });
      worker.start();
      try {
        assertThat(gate.awaitArrived(10_000)).as("page 5 arrived and is parked on the server").isTrue();
        awaitStatus(id, "RUNNING");
        assertThat(usage()).as("the mid-read ledger holds the delivered rows before the cancel").isEqualTo(200);
        call(post("/api/data-platform/jobs/" + id + "/cancel"), null, admin, 200);
        worker.join(10000);
        assertThat(worker.isAlive()).as("the blocked cursor reader must be freed by the cancel").isFalse();
        DatasetJob job = jobs.findById(id).orElseThrow();
        assertThat(job.getStatus()).isEqualTo("CANCELLED");
        assertThat(job.getArtifactKey()).isNull();
        assertThat(usage()).as("cancel refunds the reserved rows to zero").isZero();
        assertThat(jobFiles(id)).isEmpty();
        assertThat(downloadStatus(id)).isNotEqualTo(200);
        gate.release(); // the late page-5 response now leaves the server — it must win nothing
        api.awaitQuiesce(10000);
        assertThat(api.requestsForCursor("cur-4")).isEqualTo(1); // the parked page was requested once
        assertThat(api.paths().stream().filter(path -> path.endsWith("cursor=cur-5")).count())
            .as("no page after the cancelled one").isZero();
        assertThat(chain.permitReleased().get()).as("the execution permit is released on cancel").isTrue();
        assertThat(chain.leaseClosed().get()).as("the connector lease is closed on cancel").isTrue();
        assertThat(gate.events())
            .as("auditable event order: page entered → released after the terminal CANCELLED")
            .containsExactly("server-page-5", "release", "server-page-5-resumed");
      } finally {
        gate.release(); // idempotent: a failed assertion never leaves the dispatcher parked
        worker.join(10000);
        api.awaitQuiesce(10000);
      }
    }
  }

  /** The offset twin of {@link #realChain}: same real session/stream, offset/limit registration. */
  private OffsetChain realOffsetChain(com.gmweb.datasource.http.MockOffsetApi api, HttpOffsetPagination protocol) throws Exception {
    DatasetResultMapper mapper = mock(DatasetResultMapper.class);
    DataConnectionService connections = mock(DataConnectionService.class);
    ExecutionPermits permits = mock(ExecutionPermits.class);
    AtomicBoolean permitReleased = new AtomicBoolean();
    when(permits.acquire()).thenReturn(() -> permitReleased.set(true));
    ConnectorSessions.Lease lease = mock(ConnectorSessions.Lease.class);
    AtomicBoolean leaseClosed = new AtomicBoolean();
    doAnswer(invocation -> { leaseClosed.set(true); return null; }).when(lease).close();
    when(connections.lease(5L)).thenReturn(lease);
    // build the session before stubbing: nested when() inside thenReturn() is unfinished stubbing
    var session = com.gmweb.datasource.http.HttpSessionFixtures.realHttpSession(api);
    when(lease.session()).thenReturn(session);
    var datasetView = planDatasetView();
    var physical = new ReadRequest("data.items", "/players", List.of("name"), List.of(), List.of(), 20, null, null, protocol);
    var binding = new BindingView(3, 1, 5L, "binding", "data.items", "/players",
        List.of(), List.of(), List.of(), Distribution.DEDICATED_OBJECT, true, 0, null, protocol);
    var plan = new DatasetQueryPlanner.Prepared(datasetView, physical, binding,
        new PreviewPlan((int) dataset, "Players", "HTTP_JSON", "Route", definition.context(), 20, 1000000, 5, 0, "PAGINATED", stamp, List.of()));
    when(planner.prepare(anyLong(), any())).thenReturn(plan);
    stubStreamProjection(mapper, plan);
    return new OffsetChain(new DatasetStreamFactory(planner, mapper, connections, permits), permitReleased, leaseClosed);
  }

  private void stubStreamProjection(DatasetResultMapper mapper, DatasetQueryPlanner.Prepared plan) {
    when(mapper.policySnapshot(plan)).thenReturn(Map.of());
    var fields = List.of(new Field("name", ValueType.STRING, true));
    when(mapper.projectBatch(eq(plan), any(), anyList(), any())).thenAnswer(call ->
        new DatasetResultMapper.ProjectedBatch(fields, call.getArgument(2)));
  }

  /** Waits until the scripted window at the given offset has actually been requested. */
  private void awaitWindowRequest(com.gmweb.datasource.http.MockOffsetApi api, long offset) throws Exception {
    long deadline = System.currentTimeMillis() + 5000;
    while (api.requestsForOffset(offset) == 0) {
      if (System.currentTimeMillis() > deadline) throw new AssertionError("等待窗口请求 offset=" + offset + " 超时");
      Thread.sleep(10);
    }
  }

  /** Polls the real quota ledger until the running job has reserved its first delivered batch. */
  private long awaitReservedRows() throws Exception {
    long deadline = System.currentTimeMillis() + 5000;
    long value = usage();
    while (value == 0) {
      if (System.currentTimeMillis() > deadline) throw new AssertionError("等待导出额度预占超时");
      Thread.sleep(10);
      value = usage();
    }
    return value;
  }

  private int downloadStatus(long id) throws Exception {
    return mvc.perform(get("/api/data-platform/jobs/" + id + "/content").header("Authorization", "Bearer " + admin))
        .andReturn().getResponse().getStatus();
  }

  // -- helpers ---------------------------------------------------------------

  private DatasetQueryPlanner.Prepared registeredPlan() {
    var physical = new ReadRequest("data.items", "/players", List.of("name"), List.of(), List.of(), 20, null, PROTOCOL);
    return new DatasetQueryPlanner.Prepared(planDatasetView(), physical, null,
        new PreviewPlan(dataset, "Players", "HTTP_JSON", "Default", definition.context(), 20, 1000000, 10, 0, "PAGINATED", stamp, List.of()));
  }

  private DatasetQueryPlanner.Prepared unregisteredPlan() {
    var physical = new ReadRequest("data.items", "/players", List.of("name"), List.of(), List.of(), 20, null, null);
    return new DatasetQueryPlanner.Prepared(planDatasetView(), physical, null,
        new PreviewPlan(dataset, "Players", "HTTP_JSON", "Default", definition.context(), 20, 1000000, 10, 0, "PAGINATED", stamp, List.of()));
  }

  /** H20 受理装配读取 Prepared.dataset().fields() 作为字段元数据（真实 planner 不变式）。 */
  private DatasetView planDatasetView() {
    return new DatasetView(dataset, game, "players", "Players", List.of(new Field("name", ValueType.STRING, false)), 0);
  }

  /** Page-shaped batches: the export runner reads 200-row batches until the terminal one. */
  private DatasetStream.Batch batch(AtomicInteger offset, int size, boolean hasMore) {
    List<Map<String, Object>> rows = new ArrayList<>();
    for (int index = 0; index < size; index++) {
      int id = offset.incrementAndGet();
      rows.add(Map.of("name", "player-" + id));
    }
    return new DatasetStream.Batch(List.of(new Field("name", ValueType.STRING, true)), rows, hasMore,
        "HTTP 逐页分页读取；不提供跨页快照，完整以协议结束标记确认为准");
  }

  /** The 425-row read arrives as 200 + 200 + 25 across the runner's 200-row batches. */
  private int sizes(int batch) { return switch (batch) { case 1, 2 -> 200; default -> 25; }; }

  private long usage() { return jdbc.queryForObject("select coalesce(sum(used_rows),0) from dataset_export_usage", Long.class); }

  private List<Path> jobFiles(long id) throws Exception {
    try (var files = Files.list(directory)) {
      return files.filter(path -> path.getFileName().toString().startsWith(id + "-")).toList();
    }
  }

  private void awaitStatus(long id, String status) throws Exception {
    long deadline = System.currentTimeMillis() + 5000;
    while (!status.equals(jobs.findById(id).orElseThrow().getStatus())) {
      if (System.currentTimeMillis() > deadline) throw new AssertionError("等待任务状态 " + status + " 超时");
      Thread.sleep(10);
    }
  }

  private MockHttpServletRequestBuilder submitRequest() {
    return post("/api/data-platform/questions/" + question + "/exports").header("Authorization", "Bearer " + admin);
  }

  private long submit(String key) throws Exception {
    long id = call(submitRequest(), Map.of("version", 0, "requestKey", key), admin, 200).path("id").asLong();
    approve(id); // G-2：受理产生 PENDING；批准为合法冻结行后才可领取（幂等重提交为 ALREADY_DECIDED）
    return id;
  }

  private long submit(String key, String format) throws Exception {
    long id = call(submitRequest(), Map.of("version", 0, "requestKey", key, "format", format), admin, 200).path("id").asLong();
    approve(id);
    return id;
  }

  private long submit() throws Exception { return submit(UUID.randomUUID().toString()); }

  private void approve(long id) {
    DatasetJob job = jobs.findById(id).orElseThrow();
    var authentication = new org.springframework.security.authentication.UsernamePasswordAuthenticationToken(approver, null, java.util.List.of());
    authentication.setDetails(1L);
    org.springframework.security.core.context.SecurityContextHolder.getContext().setAuthentication(authentication);
    com.gmweb.security.TenantContext.set(1L);
    try {
      decisions.decide(new ExportApprovalDecisionCommand(id, ExportApprovalDecisionCommand.Verdict.APPROVE, job.getApprovalFingerprint()));
    } finally {
      org.springframework.security.core.context.SecurityContextHolder.clearContext();
      com.gmweb.security.TenantContext.clear();
    }
  }

  private String login(String role) throws Exception { return loginAs(registerUser(role)); }

  private String loginAs(String username) throws Exception {
    return call(post("/api/auth/login"), Map.of("username", username, "password", "http-export-test-password"), null, 200).path("token").asText();
  }

  private String registerUser(String role) {
    String username = "http-export-" + UUID.randomUUID(); User user = new User(); user.setUsername(username); user.setPassword(encoder.encode("http-export-test-password")); user.setRole(role); user.setTenantId(1L); users.save(user);
    return username;
  }

  private JsonNode call(MockHttpServletRequestBuilder request, Object body, String token, int expected) throws Exception {
    if (token != null) request.header("Authorization", "Bearer " + token);
    if (body != null) request.contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsBytes(body));
    var response = mvc.perform(request).andReturn().getResponse();
    assertThat(response.getStatus()).as("HTTP status; safe response: %s", response.getContentAsString().replaceAll("\"token\":\"[^\"]+\"", "\"token\":\"[REDACTED]\"")).isEqualTo(expected);
    return json.readTree(response.getContentAsString()).path("data");
  }
}
