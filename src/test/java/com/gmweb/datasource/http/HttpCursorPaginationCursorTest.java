package com.gmweb.datasource.http;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.gmweb.datasource.DataContract.Field;
import com.gmweb.datasource.DataContract.HttpCursorPagination;
import com.gmweb.datasource.PaginationBudgetFailure;
import com.gmweb.remote.RemoteHttpClient;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.OptionalInt;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.web.reactive.function.client.WebClient;
import reactor.core.publisher.Mono;

/**
 * Integrity acceptance for the cursor-pagination HTTP adapter against an isolated local test API
 * (H03-HTTP-CURSOR-IMPLEMENTATION R1). Positive reads advance by the server-returned opaque
 * cursor, one request per page, credentials on every request; every first-layer observable
 * anomaly — duplicate cursor, stuck cursor, empty/blank cursor, missing cursor while next is
 * declared, non-string cursor, rogue next URL, malformed shapes — fails with a distinct reason
 * and leaves no partial success; budgets, retries, cancellation and the per-page guard reuse the
 * very same shared transport and commit gate as the page and offset cursors, proven by the same
 * latch patterns. No sleeps stand in for timing proofs (H03-CURSOR-TIMING-01 R2): the
 * close-wins and in-flight-cancel counterexamples park on entered/release {@link PageGate}
 * events whose auditable order is asserted; the remaining sleeps are genuinely elapsed-budget
 * crossings (a registered deadline that must actually pass).
 */
class HttpCursorPaginationCursorTest {
  private static final HttpCursorPagination PROTOCOL =
      new HttpCursorPagination("data.items", "data.has_next", "data.next_cursor", "cursor", null,
          100, 10000, 1000000, 100000000, 600000);

  private HttpCursorPaginationCursor cursor(MockCursorApi api, HttpCursorPagination protocol, Map<String, String> headers, Runnable guard) {
    RemoteHttpClient http = new RemoteHttpClient(WebClient.builder(), 0, 1, 5000, "", true);
    return new HttpCursorPaginationCursor(http, api.urlPrefix(), headers, "", protocol, Duration.ofSeconds(5), guard);
  }

  private List<Map<String, Object>> readRows(HttpCursorPaginationCursor cursor, int count) throws Exception {
    List<Map<String, Object>> rows = new ArrayList<>();
    for (int index = 0; index < count; index++) rows.add(cursor.next());
    return rows;
  }

  private List<Map<String, Object>> drain(HttpCursorPaginationCursor cursor) throws Exception {
    List<Map<String, Object>> rows = new ArrayList<>();
    Map<String, Object> row;
    while ((row = cursor.next()) != null) rows.add(row);
    return rows;
  }

  // ----------------------------------------------------------------- positives

  /** K1: 425 rows over five cursor pages, one request per page, no duplicates, no gaps. */
  @Test
  void readsAll425RowsAcrossCursorPagesWithoutDuplicatesOrGaps() throws Exception {
    try (MockCursorApi api = new MockCursorApi(script -> {})) {
      HttpCursorPaginationCursor cursor = cursor(api, PROTOCOL, Map.of(), null);
      List<Map<String, Object>> rows = drain(cursor);
      assertThat(rows).hasSize(425);
      assertThat(rows.stream().map(row -> row.get("id")).distinct().count()).isEqualTo(425);
      assertThat(rows.stream().mapToInt(row -> ((Number) row.get("id")).intValue()).min()).isEqualTo(OptionalInt.of(1));
      assertThat(rows.stream().mapToInt(row -> ((Number) row.get("id")).intValue()).max()).isEqualTo(OptionalInt.of(425));
      assertThat(api.paths()).hasSize(5);
      // only the registered cursor parameter ever appears; the first request carries none
      assertThat(api.paths().get(0)).isEqualTo("/players");
      assertThat(api.paths().get(1)).isEqualTo("/players?cursor=cur-1");
      assertThat(api.paths().get(4)).isEqualTo("/players?cursor=cur-4");
      assertThat(cursor.consistency()).contains("HTTP");
      assertThat(cursor.fields()).extracting(Field::name).containsExactly("id", "name");
      assertThat(cursor.confirmsCompleteRead()).isTrue();
    }
  }

  /** K2: an exact final full page ends by has_next=false, and no sixth request leaves. */
  @Test
  void exactFullFinalPageEndsOnlyWhenTheEndMarkerConfirmsIt() throws Exception {
    try (MockCursorApi api = new MockCursorApi(script -> script.totalRows = 400)) {
      HttpCursorPaginationCursor cursor = cursor(api, PROTOCOL, Map.of(), null);
      assertThat(drain(cursor)).hasSize(400);
      assertThat(api.paths()).hasSize(4); // page 4 is full (100 rows) yet ended by has_next=false
      assertThat(api.requestsForCursor("cur-4")).isZero(); // no request past the end marker
    }
  }

  /** K3: an empty source's first page is the one legal empty-terminal shape. */
  @Test
  void emptySourceCompletesWithZeroRowsAndNoFurtherRequests() throws Exception {
    try (MockCursorApi api = new MockCursorApi(script -> script.totalRows = 0)) {
      HttpCursorPaginationCursor cursor = cursor(api, PROTOCOL, Map.of(), null);
      assertThat(drain(cursor)).isEmpty();
      assertThat(cursor.fields()).isEmpty();
      assertThat(cursor.confirmsCompleteRead()).isTrue();
      assertThat(api.paths()).hasSize(1); // only the cursor-less first request
    }
  }

  /** K4: a short final page (fewer rows than the page size, has_next=false) completes. */
  @Test
  void shortFinalPageWithTheEndMarkerCompletes() throws Exception {
    try (MockCursorApi api = new MockCursorApi(script -> script.totalRows = 125)) {
      HttpCursorPaginationCursor cursor = cursor(api, PROTOCOL, Map.of(), null);
      assertThat(drain(cursor)).hasSize(125);
      assertThat(cursor.confirmsCompleteRead()).isTrue();
      assertThat(api.paths()).hasSize(2);
    }
  }

  /** A short page never implies completion: the read continues while has_next stays true. */
  @Test
  void shortNonFinalPageNeverCompletesTheRead() throws Exception {
    try (MockCursorApi api = new MockCursorApi(script -> script.totalRows = 425)) {
      HttpCursorPaginationCursor cursor = cursor(api, PROTOCOL, Map.of(), null);
      readRows(cursor, 100); // page 1
      readRows(cursor, 100); // page 2
      assertThat(cursor.confirmsCompleteRead()).isFalse(); // two pages read, end unproven
      assertThat(drain(cursor)).hasSize(225); // pages 3-5 deliver the rest
      assertThat(cursor.confirmsCompleteRead()).isTrue();
    }
  }

  /** The registered page-size parameter travels on every request when one is registered. */
  @Test
  void registeredPageSizeParameterTravelsOnEveryRequest() throws Exception {
    HttpCursorPagination withSize =
        new HttpCursorPagination("data.items", "data.has_next", "data.next_cursor", "cursor", "limit",
            100, 10000, 1000000, 100000000, 600000);
    try (MockCursorApi api = new MockCursorApi(script -> {})) {
      HttpCursorPaginationCursor cursor = cursor(api, withSize, Map.of(), null);
      assertThat(drain(cursor)).hasSize(425);
      assertThat(api.paths().get(0)).isEqualTo("/players?limit=100");
      assertThat(api.paths().get(1)).isEqualTo("/players?limit=100&cursor=cur-1");
    }
  }

  // ---------------------------------------------- first-layer counterexamples

  /** K5: a duplicate cursor (page 3 returns page 2's already-consumed token) fails before that token is ever re-requested. */
  @Test
  void duplicateCursorFailsAsNonAdvancingPagination() throws Exception {
    try (MockCursorApi api = new MockCursorApi(script -> script.duplicateCursor = true)) {
      HttpCursorPaginationCursor cursor = cursor(api, PROTOCOL, Map.of(), null);
      readRows(cursor, 200); // pages 1-2 accepted (page 3 echoes page 2's consumed token)
      assertThatThrownBy(cursor::next)
          .isInstanceOf(IllegalArgumentException.class)
          .hasMessageContaining("重复游标");
      assertThat(api.paths()).hasSize(3); // pages 1-3 requested; page 4 (cursor=cur-1 again) never leaves
      assertThat(api.paths().stream().filter(path -> path.endsWith("cursor=cur-1")).count())
          .as("the duplicated token is requested exactly once")
          .isEqualTo(1);
    }
  }

  /** K6: a stuck cursor (page 2 echoes the token it consumed) fails before re-requesting it. */
  @Test
  void stuckCursorFailsBeforeTheRequestLeaves() throws Exception {
    try (MockCursorApi api = new MockCursorApi(script -> script.stuckCursor = true)) {
      HttpCursorPaginationCursor cursor = cursor(api, PROTOCOL, Map.of(), null);
      readRows(cursor, 100); // page 1 fine
      assertThatThrownBy(cursor::next)
          .isInstanceOf(IllegalArgumentException.class)
          .hasMessageContaining("游标与本次请求相同");
      assertThat(api.paths()).hasSize(2); // page 2's own cursor is never re-requested
    }
  }

  /** K6b (deterministic): a page returning exactly the token the request consumed fails. */
  @Test
  void pageReturningTheConsumedCursorFailsAsStuckPagination() throws Exception {
    try (MockCursorApi api = new MockCursorApi(script -> {
      script.totalRows = 425;
      script.cursorOverride = "cur-1"; // page 2 consumed cur-1 and echoes cur-1 back
      script.cursorOverrideOnPage = 2;
    })) {
      HttpCursorPaginationCursor cursor = cursor(api, PROTOCOL, Map.of(), null);
      readRows(cursor, 100); // page 1 fine
      assertThatThrownBy(cursor::next)
          .isInstanceOf(IllegalArgumentException.class)
          .hasMessageContaining("分页未前进");
      assertThat(api.paths()).hasSize(2); // page 3 with cursor=cur-1 never leaves
    }
  }

  /** K7: has_next=true with the next_cursor field missing entirely is a protocol failure. */
  @Test
  void missingNextCursorWhileNextIsDeclaredFails() throws Exception {
    try (MockCursorApi api = new MockCursorApi(script -> {
      script.totalRows = 425;
      script.missingNextCursor = true; // every page omits next_cursor but says has_next=true
    })) {
      // page 1 itself declares next without any token, so construction fails at once
      assertThatThrownBy(() -> cursor(api, PROTOCOL, Map.of(), null))
          .isInstanceOf(IllegalArgumentException.class)
          .hasMessageContaining("游标为空");
      assertThat(api.paths()).hasSize(1);
    }
  }

  /** K7b: has_next=true with next_cursor="" (empty token) is a protocol failure, never sent. */
  @Test
  void blankNextCursorWhileNextIsDeclaredFailsAndIsNeverSent() throws Exception {
    try (MockCursorApi api = new MockCursorApi(script -> {
      script.totalRows = 425;
      script.blankNextCursor = true; // page 2 answers next_cursor:"" with has_next=true
    })) {
      HttpCursorPaginationCursor cursor = cursor(api, PROTOCOL, Map.of(), null);
      readRows(cursor, 100); // page 1 fine
      assertThatThrownBy(cursor::next)
          .isInstanceOf(IllegalArgumentException.class)
          .hasMessageContaining("游标为空");
      assertThat(api.paths()).hasSize(2); // an empty cursor parameter is never requested
    }
  }

  /** The token newline variant breaks JSON parsing itself; every other unsafe token is rejected. */
  @ParameterizedTest
  @ValueSource(strings = {"cur 1", "cur/1", "cur?1", "cur#1", "cur%31", "cur&1", "cur=1"})
  void structurallyInvalidCursorTokensAreRejectedBeforeAnyRequest(String token) throws Exception {
    try (MockCursorApi api = new MockCursorApi(script -> {
      script.totalRows = 425;
      script.cursorOverride = token;
      script.cursorOverrideOnPage = 1; // page 1 returns the unsafe token
    })) {
      // the eager first page carries the unsafe token, so construction itself fails and the
      // token is never written into any request
      assertThatThrownBy(() -> cursor(api, PROTOCOL, Map.of(), null))
          .isInstanceOf(IllegalArgumentException.class)
          .hasMessageContaining("游标为空或包含不支持的字符");
      assertThat(api.paths()).hasSize(1); // only page 1's own request left the platform
    }
  }

  /** K8b: a non-string cursor token (JSON number) is structurally invalid. */
  @Test
  void nonStringCursorTokenFails() throws Exception {
    try (MockCursorApi api = new MockCursorApi(script -> {
      script.totalRows = 425;
      script.cursorAsNumber = true; // page 2 answers next_cursor as a bare JSON number
      script.cursorOverride = "2"; // the number token itself; page 2 consumed cur-1
      script.cursorOverrideOnPage = 2;
    })) {
      HttpCursorPaginationCursor cursor = cursor(api, PROTOCOL, Map.of(), null);
      readRows(cursor, 100);
      assertThatThrownBy(cursor::next)
          .isInstanceOf(IllegalArgumentException.class)
          .hasMessageContaining("游标为空或包含不支持的字符");
      assertThat(api.paths()).hasSize(2); // the numeric token never leaves the platform
    }
  }

  /** K9: malformed protocol responses fail with distinct reasons. */
  @Test
  void malformedProtocolResponsesFailWithDistinctReasons() throws Exception {
    assertViolation(script -> script.missingHasNext = true, "无法确认结束状态");
    assertViolation(script -> script.hasNextAsString = true, "缺失或不是布尔值");
    assertViolation(script -> script.itemsAsObject = true, "不是数组");
    assertViolation(script -> script.itemAsString = true, "数据对象组成");
  }

  /** K10: URLs returned by the server are never requested; only registered parameters appear. */
  @Test
  void serverProvidedNextUrlsAreNeverRequested() throws Exception {
    try (MockCursorApi api = new MockCursorApi(script -> script.rogueNextUrl = true)) {
      List<Map<String, Object>> rows = drain(cursor(api, PROTOCOL, Map.of(), null));
      assertThat(rows).hasSize(425);
      assertThat(api.paths()).allMatch(path -> !path.contains("steal") && (path.equals("/players") || path.contains("cursor=cur-")));
    }
  }

  /** K11: a page over the registered page size is rejected (the eager first page carries it). */
  @Test
  void pageOverTheRegisteredPageSizeFails() throws Exception {
    try (MockCursorApi api = new MockCursorApi(script -> script.pageSize = 101)) {
      // the server answers 101 rows while the registration caps pages at 100
      assertThatThrownBy(() -> cursor(api, PROTOCOL, Map.of(), null))
          .isInstanceOf(IllegalArgumentException.class)
          .hasMessageContaining("超过登记页大小");
      assertThat(api.paths()).hasSize(1); // the oversized page itself is never re-requested
    }
  }

  /** K12: an empty page with has_next=true is a protocol violation, not a completion. */
  @Test
  void emptyPageWithNextFailsAsProtocolViolation() throws Exception {
    try (MockCursorApi api = new MockCursorApi(script -> {
      script.totalRows = 425;
      script.emptyPageWithNext = true; // page 2 answers items=[] with has_next=true
    })) {
      HttpCursorPaginationCursor cursor = cursor(api, PROTOCOL, Map.of(), null);
      readRows(cursor, 100); // page 1 is fine
      assertThatThrownBy(cursor::next)
          .isInstanceOf(IllegalArgumentException.class)
          .hasMessageContaining("空页但声明还有下一页");
      assertThat(api.paths()).hasSize(2);
    }
  }

  private void assertViolation(java.util.function.Consumer<MockCursorApi.Script> script, String expectedMessage) throws Exception {
    try (MockCursorApi api = new MockCursorApi(script)) {
      // every scripted violation corrupts the first page, which is read eagerly at construction
      assertThatThrownBy(() -> cursor(api, PROTOCOL, Map.of(), null))
          .isInstanceOf(IllegalArgumentException.class)
          .hasMessageContaining(expectedMessage);
    }
  }

  // ------------------------------------------------- budgets, retries, deadline

  @Test
  void requestBudgetFailsBeforeExtraRequestsAndItsExactValueCompletes() throws Exception {
    try (MockCursorApi api = new MockCursorApi(script -> {})) {
      HttpCursorPagination tight = new HttpCursorPagination("data.items", "data.has_next", "data.next_cursor", "cursor", null,
          100, 3, 1000000, 100000000, 600000);
      HttpCursorPaginationCursor cursor = cursor(api, tight, Map.of(), null);
      assertThat(readRows(cursor, 300)).hasSize(300);
      assertThatThrownBy(cursor::next)
          .isInstanceOf(PaginationBudgetFailure.class)
          .hasMessageContaining("超过总请求数预算");
      assertThat(api.paths()).hasSize(3);
    }
    try (MockCursorApi api = new MockCursorApi(script -> {})) {
      HttpCursorPagination exact = new HttpCursorPagination("data.items", "data.has_next", "data.next_cursor", "cursor", null,
          100, 5, 1000000, 100000000, 600000);
      HttpCursorPaginationCursor cursor = cursor(api, exact, Map.of(), null);
      assertThat(drain(cursor)).hasSize(425); // exactly five requests: within the budget
      assertThat(api.paths()).hasSize(5);
    }
  }

  @Test
  void rowBudgetStopsBeforeFetchingMoreWhenMoreIsDeclared() throws Exception {
    try (MockCursorApi api = new MockCursorApi(script -> {})) {
      HttpCursorPagination tight = new HttpCursorPagination("data.items", "data.has_next", "data.next_cursor", "cursor", null,
          100, 10000, 300, 100000000, 600000);
      HttpCursorPaginationCursor cursor = cursor(api, tight, Map.of(), null);
      assertThat(readRows(cursor, 300)).hasSize(300);
      assertThatThrownBy(cursor::next)
          .isInstanceOf(PaginationBudgetFailure.class)
          .hasMessageContaining("已达总行数预算");
      assertThat(api.paths()).hasSize(3); // page 4 is never requested once the budget is reached
    }
  }

  /** A row budget exactly equal to the source completes without a budget failure. */
  @Test
  void rowBudgetExactlyEqualToTheSourceCompletes() throws Exception {
    try (MockCursorApi api = new MockCursorApi(script -> {})) {
      HttpCursorPagination exact = new HttpCursorPagination("data.items", "data.has_next", "data.next_cursor", "cursor", null,
          100, 10000, 425, 100000000, 600000);
      HttpCursorPaginationCursor cursor = cursor(api, exact, Map.of(), null);
      assertThat(drain(cursor)).hasSize(425);
      assertThat(cursor.confirmsCompleteRead()).isTrue();
    }
  }

  @Test
  void byteBudgetFailsWhenCumulativeResponsesExceedTheLimit() throws Exception {
    try (MockCursorApi api = new MockCursorApi(script -> {})) {
      HttpCursorPagination tight = new HttpCursorPagination("data.items", "data.has_next", "data.next_cursor", "cursor", null,
          100, 10000, 1000000, 2048, 600000);
      assertThatThrownBy(() -> cursor(api, tight, Map.of(), null))
          .isInstanceOf(PaginationBudgetFailure.class)
          .hasMessageContaining("超过总字节数预算");
      assertThat(api.paths()).hasSize(1);
    }
  }

  @Test
  void timeBudgetFailsWhenElapsedExceedsTheLimit() throws Exception {
    try (MockCursorApi api = new MockCursorApi(script -> script.delayMs = 1100)) {
      HttpCursorPagination tight = new HttpCursorPagination("data.items", "data.has_next", "data.next_cursor", "cursor", null,
          100, 10000, 1000000, 100000000, 1000);
      assertThatThrownBy(() -> cursor(api, tight, Map.of(), null))
          .isInstanceOf(PaginationBudgetFailure.class)
          .hasMessageContaining("超过总耗时预算");
      assertThat(api.paths()).hasSize(1); // budget exhausted: zero further requests
    }
  }

  /** K13: bounded 429 retries with a capped Retry-After, then failure once exhausted. */
  @Test
  void rateLimitRetriesAreBounded() throws Exception {
    try (MockCursorApi api = new MockCursorApi(script -> {
      script.rateLimitOnPage = 2;
      script.rateLimitTimes = 2;
      script.retryAfter = "0";
    })) {
      HttpCursorPaginationCursor cursor = cursor(api, PROTOCOL, Map.of(), null);
      assertThat(drain(cursor)).hasSize(425); // two capped 429 retries on page 2, then success
      assertThat(api.requestsForCursor("cur-1")).isEqualTo(3);
    }
    try (MockCursorApi limited = new MockCursorApi(script -> {
      script.rateLimitOnPage = 1;
      script.rateLimitTimes = 99;
      script.retryAfter = "0";
    })) {
      // the exhausted 429 retries surface at construction time (first page is read eagerly)
      assertThatThrownBy(() -> cursor(limited, PROTOCOL, Map.of(), null))
          .isInstanceOf(IllegalArgumentException.class)
          .hasMessageContaining("限流（HTTP 429）");
      assertThat(limited.paths()).hasSize(4); // one request plus three bounded 429 retries
    }
  }

  /** K14: 429 Retry-After beyond the cap is clamped to 30 seconds (bounded backoff). */
  @Test
  void oversizedRetryAfterIsClampedToTheCap() {
    assertThat(HttpPaginationCursor.retryAfterMs("3600")).isEqualTo(30_000);
    assertThat(HttpPaginationCursor.retryAfterMs("not-a-number")).isEqualTo(1_000);
    assertThat(HttpPaginationCursor.retryAfterMs(null)).isEqualTo(1_000);
    assertThat(HttpPaginationCursor.retryAfterMs("-5")).isZero();
  }

  /** K15: an oversized 429 error body fails immediately with zero retry subscriptions. */
  @Test
  void oversizedErrorBodyCountsOnceAndIsNeverRetried() throws Exception {
    HttpCursorPagination tight = new HttpCursorPagination("data.items", "data.has_next", "data.next_cursor", "cursor", null,
        100, 10000, 1000000, 1024, 600000);
    AtomicInteger subscriptions = new AtomicInteger();
    RemoteHttpClient oversized = mock(RemoteHttpClient.class);
    when(oversized.getControlled(anyString(), anyMap(), any(Duration.class))).thenAnswer(call -> {
      int number = subscriptions.incrementAndGet();
      if (number == 1)
        return Mono.just(new RemoteHttpClient.ControlledGet(200, null, pageBody(true, 0, 600)));
      return Mono.just(new RemoteHttpClient.ControlledGet(429, "0", new byte[2048]));
    });
    HttpCursorPaginationCursor cursor = new HttpCursorPaginationCursor(
        oversized, "https://example.invalid/players", Map.of(), "", tight, Duration.ofSeconds(30), null);
    assertThat(cursor.next()).isNotNull(); // buffered page-1 row
    assertThatThrownBy(cursor::next) // the oversized 429 body fails the next fetch
        .isInstanceOf(PaginationBudgetFailure.class)
        .hasMessageContaining("超过总字节数预算");
    assertThat(subscriptions.get()).as("no retry after the error body exceeded the budget").isEqualTo(2);
  }

  /** K16: a second-page persistent 500 fails after the two bounded 5xx retries. */
  @Test
  void secondPageServerFailureFailsAfterBoundedRetries() throws Exception {
    try (MockCursorApi api = new MockCursorApi(script -> script.failOnPage = 2)) {
      HttpCursorPaginationCursor cursor = cursor(api, PROTOCOL, Map.of(), null);
      readRows(cursor, 100);
      assertThatThrownBy(cursor::next)
          .isInstanceOf(IllegalArgumentException.class)
          .hasMessageContaining("远端服务暂时不可用（HTTP 500）");
      assertThat(api.requestsForCursor("cur-1")).isEqualTo(3); // one request plus the two bounded 5xx retries
    }
  }

  /** K17: a 503 on the second page follows the same bounded 5xx policy as 500. */
  @Test
  void secondPageServiceUnavailableFailsAfterBoundedRetries() throws Exception {
    try (MockCursorApi api = new MockCursorApi(script -> {
      script.failOnPage = 2;
      script.failStatus = 503;
    })) {
      HttpCursorPaginationCursor cursor = cursor(api, PROTOCOL, Map.of(), null);
      readRows(cursor, 100);
      assertThatThrownBy(cursor::next)
          .isInstanceOf(IllegalArgumentException.class)
          .hasMessageContaining("远端服务暂时不可用（HTTP 503）");
      assertThat(api.requestsForCursor("cur-1")).isEqualTo(3);
    }
  }

  /** K18: an authentication failure (401) never retries. */
  @Test
  void authenticationFailureNeverRetries() throws Exception {
    try (MockCursorApi api = new MockCursorApi(script -> script.requiredAuthorization = "Bearer right")) {
      assertThatThrownBy(() -> cursor(api, PROTOCOL, Map.of("Authorization", "Bearer wrong"), null))
          .isInstanceOf(IllegalArgumentException.class)
          .hasMessageContaining("认证失败不重试");
      assertThat(api.paths()).hasSize(1);
    }
  }

  /**
   * K19: a later final page whose processing crosses the deadline commits nothing and confirms
   * nothing — the gate's deadline re-check runs before any state is written, while rows committed
   * inside the budget stay deliverable historical batches.
   */
  @Test
  void deadlineCrossedWhileProcessingTheFinalPageCommitsNothing() throws Exception {
    try (MockCursorApi api = new MockCursorApi(script -> script.totalRows = 150);
        HttpProcessingPause pause = HttpProcessingPause.onEndMarkerResolution(2, "data.has_next", 1500)) {
      HttpCursorPagination tight = new HttpCursorPagination("data.items", "data.has_next", "data.next_cursor", "cursor", null,
          100, 10000, 1000000, 100000000, 1000);
      HttpCursorPaginationCursor cursor = cursor(api, tight, Map.of(), null);
      assertThat(readRows(cursor, 100)).hasSize(100); // page 1 committed inside the budget
      assertThatThrownBy(cursor::next) // page 2's processing crosses the deadline
          .isInstanceOf(PaginationBudgetFailure.class)
          .hasMessageContaining("超过总耗时预算");
      assertThat(cursor.confirmsCompleteRead()).isFalse(); // the late end marker proves nothing
      assertThat(api.paths()).hasSize(2); // zero further requests after the breach
    }
  }

  // ---------------------------------------------------- cancellation and guard

  @Test
  void closeCancelsFurtherReadsAndIsIdempotent() throws Exception {
    try (MockCursorApi api = new MockCursorApi(script -> {})) {
      HttpCursorPaginationCursor cursor = cursor(api, PROTOCOL, Map.of(), null);
      assertThat(cursor.next()).isNotNull();
      cursor.close();
      cursor.close();
      assertThatThrownBy(cursor::next)
          .isInstanceOf(IllegalStateException.class)
          .hasMessageContaining("查询会话已关闭");
    }
  }

  /**
   * K20: close from another thread cancels an in-flight page request. Page 2's server response is
   * parked on an event gate; the main thread observes the page's arrival, completes {@code close()}
   * and asserts the reader is freed by cancellation — all while the remote response is still
   * held. Only then is the late response released: it must win nothing (no commit, no buffer
   * residue, no page-3 request). The entered → close-completed → reader-freed → released ordering
   * replaces the former fixed 5s delay and request-count polling (H03-CURSOR-TIMING-01 R2).
   */
  @Test
  void closeFromAnotherThreadCancelsAnInFlightPageRequestWithinABoundedTime() throws Exception {
    PageGate gate = new PageGate();
    try (MockCursorApi api = new MockCursorApi(script -> {
      script.gateOnPage = 2; // page 2 parks on the server until the test releases it
      script.gate = gate;
    })) {
      RemoteHttpClient http = new RemoteHttpClient(WebClient.builder(), 0, 1, 30_000, "", true);
      HttpCursorPaginationCursor cursor =
          new HttpCursorPaginationCursor(http, api.urlPrefix(), Map.of(), "", PROTOCOL, Duration.ofSeconds(30), null);
      assertThat(readRows(cursor, 100)).hasSize(100); // page 1 done
      HttpCursorCommitter commit = cursor.committer();
      CountDownLatch readerDone = new CountDownLatch(1);
      AtomicReference<Throwable> failure = new AtomicReference<>();
      Thread reader = new Thread(() -> {
        try {
          Map<String, Object> row = cursor.next();
          if (row != null) failure.set(new AssertionError("cancelled page must not publish a row"));
        } catch (Throwable expected) {
          failure.set(expected);
        } finally {
          readerDone.countDown();
        }
      }, "h03-cursor-r2-inflight-close");
      try {
        reader.start();
        assertThat(gate.awaitArrived(2_000)).as("page-2 request arrived and is parked server-side").isTrue();
        cursor.close(); // must not wait for the parked page; cancels the in-flight request
        gate.observe("close-completed");
        assertThat(readerDone.await(2, TimeUnit.SECONDS))
            .as("reader freed by cancellation while the response is still held")
            .isTrue();
        gate.observe("reader-freed");
        assertThat(failure.get()).isInstanceOf(IllegalStateException.class);
        assertThat(failure.get().getMessage()).matches(".*(查询已取消|查询会话已关闭).*");
        gate.release(); // the late page-2 response now leaves the server
        api.awaitQuiesce(10_000);
        // the late response wins nothing: page-1 state is the terminal state
        assertThat(commit.committedRowCount()).as("no late commit").isEqualTo(100);
        assertThat(commit.bufferedRowCount()).as("no buffer residue").isZero();
        assertThat(commit.endMarkerConfirmed()).isFalse();
        assertThat(commit.seenFingerprintCount()).isEqualTo(1);
        assertThatThrownBy(cursor::next)
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("查询会话已关闭");
        assertThat(api.requestsForCursor("cur-1")).isEqualTo(1); // the parked page was requested once
        assertThat(api.requestsForCursor("cur-2")).as("no page after the cancelled one").isZero();
        assertThat(gate.events())
            .as("auditable event order: entered → close completed → reader freed → released")
            .containsExactly(
                "server-page-2", "close-completed", "reader-freed", "release", "server-page-2-resumed");
      } finally {
        gate.release(); // idempotent: a failed assertion never leaves the dispatcher parked
        cursor.close();
        reader.join(2_000);
        api.awaitQuiesce(10_000);
      }
    }
  }

  /** K21: the guard runs before every page request and its failure aborts incompletely. */
  @Test
  void guardRunsBeforeEveryPageAndItsFailureAbortsIncompletely() throws Exception {
    try (MockCursorApi api = new MockCursorApi(script -> {})) {
      AtomicInteger calls = new AtomicInteger();
      HttpCursorPaginationCursor cursor = cursor(api, PROTOCOL, Map.of(), () -> {
        if (calls.incrementAndGet() == 2) throw new IllegalStateException("字段权限或脱敏规则已变化，请重新运行");
      });
      assertThat(readRows(cursor, 100)).hasSize(100); // guard ran once for page 1
      assertThatThrownBy(cursor::next) // guard runs again before page 2 and reports the revocation
          .isInstanceOf(IllegalStateException.class)
          .hasMessageContaining("字段权限或脱敏规则已变化");
      assertThat(calls.get()).isEqualTo(2);
      assertThat(api.paths()).hasSize(1); // page 2 is never requested once the guard fails
    }
  }

  // ------------------------------------------- commit/close ordering latches

  /**
   * K22 (close wins): a commit arriving after close completed leaves all five states untouched.
   * The page-2 end-marker resolution parks on an event gate; the main thread observes the
   * arrival, completes {@code close()} and only then releases the gate — a deterministic
   * entered → close-completed → resumed ordering (H03-CURSOR-TIMING-01 R2). The pending commit
   * then arrives at the gate and is rejected by the closed check with zero new state.
   */
  @Test
  void commitArrivingAfterCloseWinsNothingAcrossAllFiveStates() throws Exception {
    PageGate gate = new PageGate();
    try (MockCursorApi api = new MockCursorApi(script -> script.totalRows = 150)) {
      HttpCursorPaginationCursor cursor = cursor(api, PROTOCOL, Map.of(), null);
      assertThat(readRows(cursor, 100)).hasSize(100); // page 1 committed
      HttpCursorCommitter commit = cursor.committer();
      long rowsBefore = commit.committedRowCount();
      int fingerprintsBefore = commit.seenFingerprintCount();
      List<Field> fieldsBefore = commit.inferredFieldsOrNull();
      boolean endedBefore = commit.endMarkerConfirmed();
      CountDownLatch readerDone = new CountDownLatch(1);
      AtomicReference<Throwable> failure = new AtomicReference<>();
      Thread reader = new Thread(() -> {
        // the pause fixture is created here so the stub applies to this thread's resolve calls
        try (HttpProcessingPause pause = HttpProcessingPause.onEndMarkerResolution(1, "data.has_next", gate)) {
          try {
            if (cursor.next() != null) failure.set(new AssertionError("a post-close commit must publish nothing"));
          } catch (Throwable expected) {
            failure.set(expected);
          }
        } finally {
          readerDone.countDown();
        }
      }, "h03-cursor-r2-close-wins");
      try {
        reader.start();
        assertThat(gate.awaitArrived(2_000)).as("page-2 end-marker resolution entered").isTrue();
        cursor.close(); // close completes while page 2 is still parked in parsing
        gate.observe("close-completed");
        gate.release(); // only now may the pending commit arrive at the gate
        assertThat(readerDone.await(5, TimeUnit.SECONDS)).isTrue();
        assertThat(failure.get())
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("查询会话已关闭");
        assertThat(commit.committedRowCount()).as("rowsRead unchanged").isEqualTo(rowsBefore);
        assertThat(commit.endMarkerConfirmed()).as("endConfirmed unchanged").isEqualTo(endedBefore);
        assertThat(commit.bufferedRowCount()).as("buffer cleared by close, no residue").isZero();
        assertThat(commit.seenFingerprintCount()).as("no new fingerprint").isEqualTo(fingerprintsBefore);
        assertThat(commit.inferredFieldsOrNull()).as("no new fields write").isSameAs(fieldsBefore);
        assertThat(api.paths()).hasSize(2); // zero later subscription
        assertThat(gate.events())
            .as("auditable event order: entered → close completed → released")
            .containsExactly(
                "end-marker-resolution-1", "close-completed", "release", "end-marker-resolution-1-resumed");
      } finally {
        gate.release(); // idempotent: a failed assertion never leaves the reader parked
        cursor.close();
        reader.join(2_000);
        api.awaitQuiesce(10_000);
      }
    }
  }

  /** K23 (timely control, no close race): the batch commits and delivers normally. */
  @Test
  void timelyCommitWithoutCloseDeliversTheBatch() throws Exception {
    try (MockCursorApi api = new MockCursorApi(script -> script.totalRows = 150);
        HttpProcessingPause pause = HttpProcessingPause.onEndMarkerResolution(2, "data.has_next", 200)) {
      HttpCursorPaginationCursor cursor = cursor(api, PROTOCOL, Map.of(), null);
      assertThat(readRows(cursor, 100)).hasSize(100);
      HttpCursorCommitter commit = cursor.committer();
      long rowsBefore = commit.committedRowCount();
      assertThat(cursor.next()).containsEntry("id", 101); // page 2 commits after the in-budget pause
      assertThat(commit.committedRowCount()).isEqualTo(rowsBefore + 50);
      assertThat(drain(cursor)).hasSize(49); // the rest of page 2 delivers
      assertThat(cursor.confirmsCompleteRead()).isTrue();
      assertThat(api.paths()).hasSize(2);
    }
  }

  /**
   * K24 (commit wins): a fully applied commit before close keeps its rows read, fingerprints,
   * fields and end proof; close only clears the undelivered buffer.
   */
  @Test
  void commitWinningBeforeCloseKeepsHistoryAndOnlyClearsTheUndeliveredBuffer() throws Exception {
    try (MockCursorApi api = new MockCursorApi(script -> script.totalRows = 150)) {
      HttpCursorPaginationCursor cursor = cursor(api, PROTOCOL, Map.of(), null);
      List<Map<String, Object>> delivered = readRows(cursor, 100); // page 1: a delivered batch
      assertThat(delivered).hasSize(100);
      HttpCursorCommitter commit = cursor.committer();
      assertThat(cursor.next()).containsEntry("id", 101); // page 2 (final) commits, one row delivered
      assertThat(commit.committedRowCount()).isEqualTo(150);
      assertThat(commit.endMarkerConfirmed()).isTrue();
      assertThat(commit.seenFingerprintCount()).isEqualTo(2);
      int bufferedBeforeClose = commit.bufferedRowCount();
      assertThat(bufferedBeforeClose).isEqualTo(49); // committed but not yet delivered
      cursor.close();
      assertThat(commit.committedRowCount()).as("row count is history, not revoked").isEqualTo(150);
      assertThat(commit.endMarkerConfirmed()).as("end proof is history, not revoked").isTrue();
      assertThat(commit.seenFingerprintCount()).isEqualTo(2);
      assertThat(commit.bufferedRowCount()).as("only the undelivered buffer is cleared").isZero();
      assertThat(delivered).hasSize(100); // delivered historical batches stay with the caller
    }
  }

  // ------------------------------------------------------------------ helpers

  /** Single-row page body padded inside the row name to an exact byte size. */
  private static byte[] pageBody(boolean hasNext, int page, int targetBytes) {
    String prefix = "{\"data\":{\"items\":[{\"id\":" + (page + 1) + ",\"name\":\"row-" + page;
    String suffix = "\"}],\"has_next\":" + hasNext + ",\"next_cursor\":\"cur-" + page + "\"}}";
    int pad = targetBytes - prefix.length() - suffix.length();
    if (pad < 0) throw new IllegalArgumentException("fixture target too small");
    return (prefix + "x".repeat(pad) + suffix).getBytes(StandardCharsets.UTF_8);
  }
}
