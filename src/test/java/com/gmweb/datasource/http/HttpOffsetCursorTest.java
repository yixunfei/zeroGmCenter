package com.gmweb.datasource.http;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.gmweb.datasource.DataContract.Field;
import com.gmweb.datasource.DataContract.HttpOffsetPagination;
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
 * Integrity acceptance for the offset/limit HTTP pagination adapter against an isolated local
 * test API (H03-HTTP-OFFSET-DESIGN-D05 §11 matrix). Positive windows advance by the registered
 * limit from offset 0; every first-layer observable anomaly fails with a distinct reason; the
 * documented layer-2/layer-3 restrictions (short window, skipping vendor) are recorded, never
 * rejected; budgets, cancellation and the per-window guard reuse the very same shared transport
 * and commit gate as the page cursor (R44), proven here by the same-typed R41–R43 latch tests.
 */
class HttpOffsetCursorTest {
  private static final HttpOffsetPagination PROTOCOL =
      new HttpOffsetPagination("data.items", "data.has_next", "data.offset", "offset", "limit", 100, 10000, 1000000, 100000000, 600000);

  private HttpOffsetCursor cursor(MockOffsetApi api, HttpOffsetPagination protocol, Map<String, String> headers, Runnable guard) {
    RemoteHttpClient http = new RemoteHttpClient(WebClient.builder(), 0, 1, 5000, "", true);
    return new HttpOffsetCursor(http, api.urlPrefix(), headers, "", protocol, Duration.ofSeconds(5), guard);
  }

  private List<Map<String, Object>> readRows(HttpOffsetCursor cursor, int count) throws Exception {
    List<Map<String, Object>> rows = new ArrayList<>();
    for (int index = 0; index < count; index++) rows.add(cursor.next());
    return rows;
  }

  private List<Map<String, Object>> drain(HttpOffsetCursor cursor) throws Exception {
    List<Map<String, Object>> rows = new ArrayList<>();
    Map<String, Object> row;
    while ((row = cursor.next()) != null) rows.add(row);
    return rows;
  }

  // ------------------------------------------------------------- positives (R1–R8b)

  /** R1: 425 rows over five fixed windows, no duplicates, no gaps, distinct rows. */
  @Test
  void readsAll425RowsAcrossFixedWindowsWithoutDuplicatesOrGaps() throws Exception {
    try (MockOffsetApi api = new MockOffsetApi(script -> {})) {
      HttpOffsetCursor cursor = cursor(api, PROTOCOL, Map.of(), null);
      List<Map<String, Object>> rows = drain(cursor);
      assertThat(rows).hasSize(425);
      assertThat(rows.stream().map(row -> row.get("id")).distinct().count()).isEqualTo(425);
      assertThat(rows.stream().mapToInt(row -> ((Number) row.get("id")).intValue()).min()).isEqualTo(OptionalInt.of(1));
      assertThat(rows.stream().mapToInt(row -> ((Number) row.get("id")).intValue()).max()).isEqualTo(OptionalInt.of(425));
      assertThat(api.paths()).hasSize(5);
      assertThat(cursor.consistency()).contains("HTTP");
      assertThat(cursor.fields()).extracting(Field::name).containsExactly("id", "name");
      assertThat(cursor.confirmsCompleteRead()).isTrue();
    }
  }

  /** R2: an exact final full window ends by has_next=false, and no sixth request leaves. */
  @Test
  void exactFullFinalWindowEndsOnlyWhenTheEndMarkerConfirmsIt() throws Exception {
    try (MockOffsetApi api = new MockOffsetApi(script -> script.totalRows = 400)) {
      List<Map<String, Object>> rows = drain(cursor(api, PROTOCOL, Map.of(), null));
      assertThat(rows).hasSize(400);
      assertThat(api.paths()).hasSize(4); // window 4 is full (100 rows) yet ended by has_next=false
      assertThat(api.requestsForOffset(400)).isZero();
    }
  }

  /** R3: an empty source's first window is the one legal empty-window shape on a compliant source. */
  @Test
  void emptySourceCompletesWithZeroRowsAndNoFurtherRequests() throws Exception {
    try (MockOffsetApi api = new MockOffsetApi(script -> script.totalRows = 0)) {
      HttpOffsetCursor cursor = cursor(api, PROTOCOL, Map.of(), null);
      List<Map<String, Object>> rows = drain(cursor);
      assertThat(rows).isEmpty();
      assertThat(cursor.fields()).isEmpty();
      assertThat(cursor.confirmsCompleteRead()).isTrue();
      assertThat(api.paths()).hasSize(1); // only the offset=0 request
      assertThat(api.requestsForOffset(100)).isZero();
    }
  }

  /**
   * R4 (response-shape test, not a compliant-source reachability claim): a forced
   * {@code items=[]} + {@code has_next=false} response is a legal terminal shape — it completes
   * with zero new rows instead of being rejected.
   */
  @Test
  void forcedEmptyFinalWindowIsALegalTerminalShape() throws Exception {
    try (MockOffsetApi api = new MockOffsetApi(script -> {
      script.totalRows = 150;
      script.finalEmptyWindow = true;
    })) {
      HttpOffsetCursor cursor = cursor(api, PROTOCOL, Map.of(), null);
      assertThat(readRows(cursor, 100)).hasSize(100); // window 1 is compliant
      assertThat(cursor.next()).isNull(); // the forced empty final window confirms completion
      assertThat(cursor.confirmsCompleteRead()).isTrue();
      assertThat(api.paths()).hasSize(2);
    }
  }

  /** R5: rows reaching the budget with no end proof stop before any further window request. */
  @Test
  void rowBudgetStopsBeforeFetchingMoreWhenMoreIsDeclared() throws Exception {
    try (MockOffsetApi api = new MockOffsetApi(script -> {})) {
      HttpOffsetPagination tight = new HttpOffsetPagination("data.items", "data.has_next", "data.offset", "offset", "limit", 100, 10000, 300, 100000000, 600000);
      HttpOffsetCursor cursor = cursor(api, tight, Map.of(), null);
      assertThat(readRows(cursor, 300)).hasSize(300);
      assertThatThrownBy(cursor::next)
          .isInstanceOf(PaginationBudgetFailure.class)
          .hasMessageContaining("已达总行数预算");
      assertThat(api.paths()).hasSize(3); // window 4 is never requested once the budget is reached
    }
  }

  /** R5 exact-success: a row budget exactly equal to the source completes without a budget failure. */
  @Test
  void rowBudgetExactlyEqualToTheSourceCompletes() throws Exception {
    try (MockOffsetApi api = new MockOffsetApi(script -> {})) {
      HttpOffsetPagination exact = new HttpOffsetPagination("data.items", "data.has_next", "data.offset", "offset", "limit", 100, 10000, 425, 100000000, 600000);
      HttpOffsetCursor cursor = cursor(api, exact, Map.of(), null);
      assertThat(drain(cursor)).hasSize(425);
      assertThat(cursor.confirmsCompleteRead()).isTrue();
    }
  }

  /** R6/R8: integral echoes pass and the first request starts strictly at offset 0. */
  @Test
  void integralOffsetEchoesPassAndTheFirstRequestStartsAtZero() throws Exception {
    try (MockOffsetApi api = new MockOffsetApi(script -> {})) {
      HttpOffsetCursor cursor = cursor(api, PROTOCOL, Map.of(), null);
      readRows(cursor, 101); // one row into window 2, so its request is on the wire
      assertThat(api.paths().get(0)).startsWith("/players?offset=0&");
      assertThat(api.paths().get(1)).startsWith("/players?offset=100&"); // fixed-step advance
      assertThat(cursor.next()).isNotNull(); // window 2's echo 100 passed
    }
  }

  /** R7: decimal and scientific echoes whose exact value is the integer offset are legal. */
  @ParameterizedTest
  @ValueSource(strings = {"0.0", "0e0"})
  void exactlyIntegralZeroEchoFormsAreLegal(String echo) throws Exception {
    try (MockOffsetApi api = new MockOffsetApi(script -> {
      script.totalRows = 1;
      script.echoOverride = echo;
    })) {
      assertThat(drain(cursor(api, PROTOCOL, Map.of(), null))).hasSize(1);
    }
  }

  @ParameterizedTest
  @ValueSource(strings = {"100.0", "1e2"})
  void exactlyIntegralNonZeroEchoFormsAreLegal(String echo) throws Exception {
    try (MockOffsetApi api = new MockOffsetApi(script -> {
      script.totalRows = 150;
      script.echoOverrideOnOffset = 100; // only window 2 echoes; window 1 stays compliant
      script.echoOverride = echo; // an exactly-integral 100 at the window that requested 100
    })) {
      HttpOffsetCursor cursor = cursor(api, PROTOCOL, Map.of(), null);
      readRows(cursor, 100);
      assertThat(cursor.next()).isNotNull(); // window 2 (offset 100) accepted the integral echo
    }
  }

  /** R8a: a naturally short final window (fewer rows than the limit, has_next=false) completes. */
  @Test
  void shortFinalWindowWithTheEndMarkerCompletes() throws Exception {
    try (MockOffsetApi api = new MockOffsetApi(script -> script.totalRows = 125)) {
      HttpOffsetCursor cursor = cursor(api, PROTOCOL, Map.of(), null);
      assertThat(drain(cursor)).hasSize(125);
      assertThat(cursor.confirmsCompleteRead()).isTrue();
      assertThat(api.paths()).hasSize(2);
    }
  }

  /**
   * R8b / L3 (layer 2, observable but not escalated): a short non-final window keeps the fixed
   * registered step — the next request starts at offset 200, not 130 — and the read continues.
   * This is a client advance-behaviour test, not a compliance positive.
   */
  @Test
  void shortNonFinalWindowAdvancesByTheRegisteredLimitNotByTheRowsReturned() throws Exception {
    try (MockOffsetApi api = new MockOffsetApi(script -> script.shortWindow = true)) {
      HttpOffsetCursor cursor = cursor(api, PROTOCOL, Map.of(), null);
      List<Map<String, Object>> rows = drain(cursor);
      assertThat(api.requestsForOffset(130)).as("never advances by the returned row count").isZero();
      assertThat(api.requestsForOffset(200)).as("the next window starts at the fixed boundary").isEqualTo(1);
      assertThat(cursor.confirmsCompleteRead()).isTrue();
      // Documented limitation, not a failure: rows 131–200 are never covered by any later window.
      assertThat(rows).hasSize(355); // 100 + 30 (short window) + 100 + 100 + 25
    }
  }

  /**
   * L1 (layer 3, truly undetectable): the V01 skipping vendor — echoes correct, no duplicates,
   * end marker false — yields 150 of 250 rows and still confirms completion. Recorded as the
   * known integrity boundary of the registered-supplier premise; never a failure here.
   */
  @Test
  void skippingVendorIsTheDocumentedUndetectableIntegrityBoundary() throws Exception {
    try (MockOffsetApi api = new MockOffsetApi(script -> {
      script.totalRows = 250;
      script.skipRows = true; // at most 50 rows per window, skipping the offset positions
    })) {
      HttpOffsetCursor cursor = cursor(api, PROTOCOL, Map.of(), null);
      List<Map<String, Object>> rows = drain(cursor);
      assertThat(rows).hasSize(150); // 50 + 50 + 50: the client cannot detect the missing rows
      assertThat(cursor.confirmsCompleteRead()).isTrue(); // the end marker alone confirms completion
      assertThat(api.paths()).hasSize(3);
    }
  }

  // -------------------------------------- first-layer counterexamples (R9–R19)

  @Test
  void emptyWindowWithNextFailsAsProtocolViolation() throws Exception {
    try (MockOffsetApi api = new MockOffsetApi(script -> {
      script.totalRows = 150;
      script.emptyPageWithNext = true;
    })) {
      HttpOffsetCursor cursor = cursor(api, PROTOCOL, Map.of(), null);
      readRows(cursor, 100); // window 1 is fine
      assertThatThrownBy(cursor::next)
          .isInstanceOf(IllegalArgumentException.class)
          .hasMessageContaining("空页但声明还有下一页");
      assertThat(api.paths()).hasSize(2);
    }
  }

  @Test
  void duplicateWindowContentFailsAsNonAdvancingPagination() throws Exception {
    try (MockOffsetApi api = new MockOffsetApi(script -> {
      script.totalRows = 250;
      script.duplicatePage = true;
    })) {
      HttpOffsetCursor cursor = cursor(api, PROTOCOL, Map.of(), null);
      readRows(cursor, 100); // window 1 is fine
      assertThatThrownBy(cursor::next)
          .isInstanceOf(IllegalArgumentException.class)
          .hasMessageContaining("重复页面");
    }
  }

  @Test
  void staleOffsetEchoFailsAsStuckPagination() throws Exception {
    try (MockOffsetApi api = new MockOffsetApi(script -> {
      script.totalRows = 250;
      script.staleEcho = true; // every window echoes 0
    })) {
      HttpOffsetCursor cursor = cursor(api, PROTOCOL, Map.of(), null);
      readRows(cursor, 100);
      assertThatThrownBy(cursor::next)
          .isInstanceOf(IllegalArgumentException.class)
          .hasMessageContaining("offset 标与请求 offset 不一致");
    }
  }

  /** R11: a registered echo field must actually be present in every response. */
  @Test
  void missingOffsetEchoFailsWhenTheEchoFieldIsRegistered() throws Exception {
    try (MockOffsetApi api = new MockOffsetApi(script -> {
      script.totalRows = 1;
      script.omitEcho = true;
    })) {
      assertThatThrownBy(() -> cursor(api, PROTOCOL, Map.of(), null))
          .isInstanceOf(IllegalArgumentException.class)
          .hasMessageContaining("offset 标与请求 offset 不一致");
    }
  }

  /** R12/R13/R14: string, fractional, high-precision and out-of-range echoes all fail. */
  @ParameterizedTest
  @ValueSource(strings = {"\"100\"", "100.5", "100.00000000000001", "99.999999999999999", "4294967297", "1e-3"})
  void nonExactEchoesFailAsStuckOrWrongWindow(String echo) throws Exception {
    try (MockOffsetApi api = new MockOffsetApi(script -> {
      script.totalRows = 150;
      script.echoOverrideOnOffset = 100; // window 1 stays compliant; window 2 carries the bad echo
      script.echoOverride = echo;
    })) {
      HttpOffsetCursor cursor = cursor(api, PROTOCOL, Map.of(), null);
      readRows(cursor, 100);
      assertThatThrownBy(cursor::next)
          .isInstanceOf(IllegalArgumentException.class)
          .hasMessageContaining("offset 标与请求 offset 不一致");
    }
  }

  /** R15: the fixed-step advance is bounded; an out-of-bounds advance fails before any request. */
  @Test
  void offsetAdvanceIsBoundedBeforeAnyRequestLeaves() {
    assertThat(HttpOffsetCursor.advanceOffset(0, 100)).isEqualTo(100);
    assertThat(HttpOffsetCursor.advanceOffset(99_999_900, 100)).isEqualTo(100_000_000); // the bound itself is legal
    assertThatThrownBy(() -> HttpOffsetCursor.advanceOffset(100_000_000 - 50, 100))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("offset 推进超出登记上限");
    assertThatThrownBy(() -> HttpOffsetCursor.advanceOffset(-1, 100))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void malformedProtocolResponsesFailWithDistinctReasons() throws Exception {
    assertViolation(script -> script.missingHasNext = true, "无法确认结束状态");
    assertViolation(script -> script.hasNextAsString = true, "缺失或不是布尔值");
    assertViolation(script -> script.itemsAsObject = true, "不是数组");
    assertViolation(script -> script.itemAsString = true, "数据对象组成");
  }

  /** R19: a window over the registered limit is rejected. */
  @Test
  void windowOverTheRegisteredLimitFails() throws Exception {
    try (MockOffsetApi api = new MockOffsetApi(script -> {
      script.totalRows = 250;
      script.oversizeWindow = true;
    })) {
      HttpOffsetCursor cursor = cursor(api, PROTOCOL, Map.of(), null);
      readRows(cursor, 100);
      assertThatThrownBy(cursor::next)
          .isInstanceOf(IllegalArgumentException.class)
          .hasMessageContaining("超过登记窗口上限");
    }
  }

  /** R18: URLs returned by the server are never requested; only registered parameters appear. */
  @Test
  void serverProvidedNextUrlsAreNeverRequested() throws Exception {
    try (MockOffsetApi api = new MockOffsetApi(script -> script.rogueNextUrl = true)) {
      List<Map<String, Object>> rows = drain(cursor(api, PROTOCOL, Map.of(), null));
      assertThat(rows).hasSize(425);
      assertThat(api.paths()).allMatch(path -> path.startsWith("/players?offset=") && !path.contains("steal"));
    }
  }

  private void assertViolation(java.util.function.Consumer<MockOffsetApi.Script> script, String expectedMessage) throws Exception {
    try (MockOffsetApi api = new MockOffsetApi(script)) {
      // every scripted violation corrupts the first window, which is read eagerly at construction
      assertThatThrownBy(() -> cursor(api, PROTOCOL, Map.of(), null))
          .isInstanceOf(IllegalArgumentException.class)
          .hasMessageContaining(expectedMessage);
    }
  }

  // ------------------------------------------------- budgets, retries, deadline (R20–R28)

  @Test
  void requestBudgetFailsBeforeExtraRequestsAndItsExactValueCompletes() throws Exception {
    try (MockOffsetApi api = new MockOffsetApi(script -> {})) {
      HttpOffsetPagination tight = new HttpOffsetPagination("data.items", "data.has_next", "data.offset", "offset", "limit", 100, 3, 1000000, 100000000, 600000);
      HttpOffsetCursor cursor = cursor(api, tight, Map.of(), null);
      assertThat(readRows(cursor, 300)).hasSize(300);
      assertThatThrownBy(cursor::next)
          .isInstanceOf(PaginationBudgetFailure.class)
          .hasMessageContaining("超过总请求数预算");
      assertThat(api.paths()).hasSize(3);
    }
    try (MockOffsetApi api = new MockOffsetApi(script -> {})) {
      HttpOffsetPagination exact = new HttpOffsetPagination("data.items", "data.has_next", "data.offset", "offset", "limit", 100, 5, 1000000, 100000000, 600000);
      HttpOffsetCursor cursor = cursor(api, exact, Map.of(), null);
      assertThat(drain(cursor)).hasSize(425); // exactly five requests: within the budget
      assertThat(api.paths()).hasSize(5);
    }
  }

  @Test
  void byteBudgetFailsWhenCumulativeResponsesExceedTheLimit() throws Exception {
    try (MockOffsetApi api = new MockOffsetApi(script -> {})) {
      HttpOffsetPagination tight = new HttpOffsetPagination("data.items", "data.has_next", "data.offset", "offset", "limit", 100, 10000, 1000000, 2048, 600000);
      assertThatThrownBy(() -> cursor(api, tight, Map.of(), null))
          .isInstanceOf(PaginationBudgetFailure.class)
          .hasMessageContaining("超过总字节数预算");
      assertThat(api.paths()).hasSize(1);
    }
  }

  /** R25: bounded 429 retries with a capped Retry-After, then failure once exhausted. */
  @Test
  void rateLimitRetriesAreBounded() throws Exception {
    try (MockOffsetApi api = new MockOffsetApi(script -> {
      script.rateLimitOnOffset = 100;
      script.rateLimitTimes = 2;
      script.retryAfter = "0";
    })) {
      HttpOffsetCursor cursor = cursor(api, PROTOCOL, Map.of(), null);
      assertThat(drain(cursor)).hasSize(425); // two capped 429 retries on window 2, then success
      assertThat(api.requestsForOffset(100)).isEqualTo(3);
    }
    try (MockOffsetApi limited = new MockOffsetApi(script -> {
      script.rateLimitOnOffset = 0;
      script.rateLimitTimes = 99;
      script.retryAfter = "0";
    })) {
      // the exhausted 429 retries surface at construction time (first window is read eagerly)
      assertThatThrownBy(() -> cursor(limited, PROTOCOL, Map.of(), null))
          .isInstanceOf(IllegalArgumentException.class)
          .hasMessageContaining("限流（HTTP 429）");
      assertThat(limited.requestsForOffset(0)).isEqualTo(4); // one request plus three bounded 429 retries
    }
  }

  /** R24: an oversized 429 error body fails immediately with zero retry subscriptions. */
  @Test
  void oversizedErrorBodyCountsOnceAndIsNeverRetried() throws Exception {
    HttpOffsetPagination tight = new HttpOffsetPagination("data.items", "data.has_next", "data.offset", "offset", "limit", 100, 10000, 1000000, 1024, 600000);
    AtomicInteger subscriptions = new AtomicInteger();
    RemoteHttpClient oversized = mock(RemoteHttpClient.class);
    when(oversized.getControlled(anyString(), anyMap(), any(Duration.class))).thenAnswer(call -> {
      int number = subscriptions.incrementAndGet();
      if (number == 1)
        return Mono.just(new RemoteHttpClient.ControlledGet(200, null, windowBody(true, 0, 600)));
      return Mono.just(new RemoteHttpClient.ControlledGet(429, "0", new byte[2048]));
    });
    HttpOffsetCursor cursor = new HttpOffsetCursor(
        oversized, "https://example.invalid/players", Map.of(), "", tight, Duration.ofSeconds(30), null);
    assertThat(cursor.next()).isNotNull(); // buffered window-1 row
    assertThatThrownBy(cursor::next) // the oversized 429 body fails the next fetch
        .isInstanceOf(PaginationBudgetFailure.class)
        .hasMessageContaining("超过总字节数预算");
    assertThat(subscriptions.get()).as("no retry after the error body exceeded the budget").isEqualTo(2);
  }

  @Test
  void secondWindowServerFailureFailsAfterBoundedRetries() throws Exception {
    try (MockOffsetApi api = new MockOffsetApi(script -> script.failOnOffset = 100)) {
      HttpOffsetCursor cursor = cursor(api, PROTOCOL, Map.of(), null);
      readRows(cursor, 100);
      assertThatThrownBy(cursor::next)
          .isInstanceOf(IllegalArgumentException.class)
          .hasMessageContaining("远端服务暂时不可用（HTTP 500）");
      assertThat(api.requestsForOffset(100)).isEqualTo(3); // one request plus the two bounded 5xx retries
    }
  }

  @Test
  void authenticationFailureNeverRetries() throws Exception {
    try (MockOffsetApi api = new MockOffsetApi(script -> script.requiredAuthorization = "Bearer right")) {
      assertThatThrownBy(() -> cursor(api, PROTOCOL, Map.of("Authorization", "Bearer wrong"), null))
          .isInstanceOf(IllegalArgumentException.class)
          .hasMessageContaining("认证失败不重试");
      assertThat(api.paths()).hasSize(1);
    }
  }

  @Test
  void timeBudgetFailsWhenElapsedExceedsTheLimit() throws Exception {
    try (MockOffsetApi api = new MockOffsetApi(script -> script.delayMs = 1100)) {
      HttpOffsetPagination tight = new HttpOffsetPagination("data.items", "data.has_next", "data.offset", "offset", "limit", 100, 10000, 1000000, 100000000, 1000);
      assertThatThrownBy(() -> cursor(api, tight, Map.of(), null))
          .isInstanceOf(PaginationBudgetFailure.class)
          .hasMessageContaining("超过总耗时预算");
      assertThat(api.paths()).hasSize(1); // budget exhausted: zero further requests
    }
  }

  /**
   * R26: a later final window whose processing crosses the deadline commits nothing and confirms
   * nothing — the gate's deadline re-check runs before any state is written, while rows committed
   * inside the budget stay delivered historical batches.
   */
  @Test
  void deadlineCrossedWhileProcessingTheFinalWindowCommitsNothing() throws Exception {
    try (MockOffsetApi api = new MockOffsetApi(script -> script.totalRows = 150);
        HttpProcessingPause pause = HttpProcessingPause.onEndMarkerResolution(2, "data.has_next", 1500)) {
      HttpOffsetPagination tight = new HttpOffsetPagination("data.items", "data.has_next", "data.offset", "offset", "limit", 100, 10000, 1000000, 100000000, 1000);
      HttpOffsetCursor cursor = cursor(api, tight, Map.of(), null);
      assertThat(readRows(cursor, 100)).hasSize(100); // window 1 committed inside the budget
      assertThatThrownBy(cursor::next) // window 2's processing crosses the deadline
          .isInstanceOf(PaginationBudgetFailure.class)
          .hasMessageContaining("超过总耗时预算");
      assertThat(cursor.confirmsCompleteRead()).isFalse(); // the late end marker proves nothing
      assertThat(api.requestsForOffset(200)).isZero(); // zero further requests after the breach
    }
  }

  // ---------------------------------------------------- cancellation and guard (R29/R30)

  @Test
  void closeCancelsFurtherReadsAndIsIdempotent() throws Exception {
    try (MockOffsetApi api = new MockOffsetApi(script -> {})) {
      HttpOffsetCursor cursor = cursor(api, PROTOCOL, Map.of(), null);
      assertThat(cursor.next()).isNotNull();
      cursor.close();
      cursor.close();
      assertThatThrownBy(cursor::next)
          .isInstanceOf(IllegalStateException.class)
          .hasMessageContaining("查询会话已关闭");
    }
  }

  /** R29: close from another thread cancels an in-flight window request within a bounded time. */
  @Test
  void closeFromAnotherThreadCancelsAnInFlightWindowRequestWithinABoundedTime() throws Exception {
    try (MockOffsetApi api = new MockOffsetApi(script -> {
      script.delayOnOffset = 100;
      script.delayOnOffsetMs = 5_000; // far beyond every bounded wait below
    })) {
      RemoteHttpClient http = new RemoteHttpClient(WebClient.builder(), 0, 1, 30_000, "", true);
      HttpOffsetCursor cursor =
          new HttpOffsetCursor(http, api.urlPrefix(), Map.of(), "", PROTOCOL, Duration.ofSeconds(30), null);
      assertThat(readRows(cursor, 100)).hasSize(100); // window 1 done
      CountDownLatch readerDone = new CountDownLatch(1);
      AtomicReference<Throwable> failure = new AtomicReference<>();
      Thread reader = new Thread(() -> {
        try {
          Map<String, Object> row = cursor.next();
          if (row != null) failure.set(new AssertionError("cancelled window must not publish a row"));
        } catch (Throwable expected) {
          failure.set(expected);
        } finally {
          readerDone.countDown();
        }
      });
      reader.start();
      try {
        assertThat(waitUntilWindowRequested(api, 100)).as("window-2 request observed").isTrue();
        cursor.close(); // must not wait for the blocked window; cancels the in-flight request
        assertThat(readerDone.await(2, TimeUnit.SECONDS))
            .as("reader freed by cancellation within the bounded wait")
            .isTrue();
        assertThat(failure.get()).isInstanceOf(IllegalStateException.class);
        assertThat(failure.get().getMessage()).matches(".*(查询已取消|查询会话已关闭).*");
        assertThatThrownBy(cursor::next)
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("查询会话已关闭");
      } finally {
        cursor.close();
        api.awaitQuiesce(7_000);
      }
    }
  }

  /** R30: the guard runs before every window request and its failure aborts incompletely. */
  @Test
  void guardRunsBeforeEveryWindowAndItsFailureAbortsIncompletely() throws Exception {
    try (MockOffsetApi api = new MockOffsetApi(script -> {})) {
      AtomicInteger calls = new AtomicInteger();
      HttpOffsetCursor cursor = cursor(api, PROTOCOL, Map.of(), () -> {
        if (calls.incrementAndGet() == 2) throw new IllegalStateException("字段权限或脱敏规则已变化，请重新运行");
      });
      assertThat(readRows(cursor, 100)).hasSize(100); // guard ran once for window 1
      assertThatThrownBy(cursor::next) // guard runs again before window 2 and reports the revocation
          .isInstanceOf(IllegalStateException.class)
          .hasMessageContaining("字段权限或脱敏规则已变化");
      assertThat(calls.get()).isEqualTo(2);
      assertThat(api.paths()).hasSize(1); // window 2 is never requested once the guard fails
    }
  }

  // ------------------------------------------- commit/close ordering latches (R41–R43)

  /**
   * R41 (close wins): a commit arriving after close completed leaves all five states untouched.
   * The processing pause is created on the reader thread (static mocks are thread-local), so the
   * end-marker resolution of window 2 parks deterministically while the main thread completes
   * {@code close()}; the pending commit then arrives at the gate and is rejected by step ①.
   */
  @Test
  void commitArrivingAfterCloseWinsNothingAcrossAllFiveStates() throws Exception {
    try (MockOffsetApi api = new MockOffsetApi(script -> script.totalRows = 150)) {
      HttpOffsetCursor cursor = cursor(api, PROTOCOL, Map.of(), null);
      assertThat(readRows(cursor, 100)).hasSize(100); // window 1 committed
      HttpCursorCommitter commit = cursor.committer();
      long rowsBefore = commit.committedRowCount();
      int fingerprintsBefore = commit.seenFingerprintCount();
      List<Field> fieldsBefore = commit.inferredFieldsOrNull();
      boolean endedBefore = commit.endMarkerConfirmed();
      CountDownLatch readerDone = new CountDownLatch(1);
      AtomicReference<Throwable> failure = new AtomicReference<>();
      Thread reader = new Thread(() -> {
        // the pause fixture is created here so the stub applies to this thread's resolve calls
        try (HttpProcessingPause pause = HttpProcessingPause.onEndMarkerResolution(1, "data.has_next", 600)) {
          try {
            if (cursor.next() != null) failure.set(new AssertionError("a post-close commit must publish nothing"));
          } catch (Throwable expected) {
            failure.set(expected);
          }
        } finally {
          readerDone.countDown();
        }
      }, "h03-offset-r41-close-wins");
      reader.start();
      assertThat(waitUntilParkedInProcessing(reader))
          .as("reader parked inside window-2 end-marker resolution").isTrue();
      cursor.close(); // close completes while window 2 is still being parsed
      assertThat(readerDone.await(3, TimeUnit.SECONDS)).isTrue();
      assertThat(failure.get())
          .isInstanceOf(IllegalStateException.class)
          .hasMessageContaining("查询会话已关闭");
      assertThat(commit.committedRowCount()).as("rowsRead unchanged").isEqualTo(rowsBefore);
      assertThat(commit.endMarkerConfirmed()).as("endConfirmed unchanged").isEqualTo(endedBefore);
      assertThat(commit.bufferedRowCount()).as("buffer cleared by close, no residue").isZero();
      assertThat(commit.seenFingerprintCount()).as("no new fingerprint").isEqualTo(fingerprintsBefore);
      assertThat(commit.inferredFieldsOrNull()).as("no new fields write").isSameAs(fieldsBefore);
      assertThat(api.requestsForOffset(200)).as("zero later subscription").isZero();
      reader.join(2000);
    }
  }

  /** R42 (timely control, no close race): the batch commits and delivers normally. */
  @Test
  void timelyCommitWithoutCloseDeliversTheBatch() throws Exception {
    try (MockOffsetApi api = new MockOffsetApi(script -> script.totalRows = 150);
        HttpProcessingPause pause = HttpProcessingPause.onEndMarkerResolution(2, "data.has_next", 200)) {
      HttpOffsetCursor cursor = cursor(api, PROTOCOL, Map.of(), null);
      assertThat(readRows(cursor, 100)).hasSize(100);
      HttpCursorCommitter commit = cursor.committer();
      long rowsBefore = commit.committedRowCount();
      assertThat(cursor.next()).containsEntry("id", 101); // window 2 commits after the in-budget pause
      assertThat(commit.committedRowCount()).isEqualTo(rowsBefore + 50);
      assertThat(drain(cursor)).hasSize(49); // the rest of window 2 delivers
      assertThat(cursor.confirmsCompleteRead()).isTrue();
      assertThat(api.requestsForOffset(200)).isZero();
    }
  }

  /**
   * R43 (commit wins): a fully applied commit before close keeps its rows read, fingerprints,
   * fields and end proof; close only clears the undelivered buffer and never revokes delivered
   * historical batches.
   */
  @Test
  void commitWinningBeforeCloseKeepsHistoryAndOnlyClearsTheUndeliveredBuffer() throws Exception {
    try (MockOffsetApi api = new MockOffsetApi(script -> script.totalRows = 150)) {
      HttpOffsetCursor cursor = cursor(api, PROTOCOL, Map.of(), null);
      List<Map<String, Object>> delivered = readRows(cursor, 100); // window 1: a delivered batch
      assertThat(delivered).hasSize(100);
      HttpCursorCommitter commit = cursor.committer();
      assertThat(cursor.next()).containsEntry("id", 101); // window 2 (final) commits, one row delivered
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

  /** Single-row window body padded inside the row name to an exact byte size. */
  private static byte[] windowBody(boolean hasNext, int offset, int targetBytes) {
    String prefix = "{\"data\":{\"items\":[{\"id\":" + (offset + 1) + ",\"name\":\"row-" + offset;
    String suffix = "\"}],\"has_next\":" + hasNext + ",\"offset\":" + offset + "}}";
    int pad = targetBytes - prefix.length() - suffix.length();
    if (pad < 0) throw new IllegalArgumentException("fixture target too small");
    return (prefix + "x".repeat(pad) + suffix).getBytes(StandardCharsets.UTF_8);
  }

  /** Polls until the server has recorded a request for the given window, within a bounded time. */
  private boolean waitUntilWindowRequested(MockOffsetApi api, long offset) throws InterruptedException {
    long deadline = System.currentTimeMillis() + 2_000;
    while (System.currentTimeMillis() < deadline) {
      if (api.requestsForOffset(offset) == 1) return true;
      Thread.sleep(10);
    }
    return api.requestsForOffset(offset) == 1;
  }

  /** Waits until the thread is parked inside the end-marker resolution pause (max 2s). */
  private boolean waitUntilParkedInProcessing(Thread thread) throws InterruptedException {
    long deadline = System.currentTimeMillis() + 2_000;
    while (System.currentTimeMillis() < deadline) {
      boolean parked = thread.getState() == Thread.State.TIMED_WAITING
          && java.util.Arrays.stream(thread.getStackTrace())
              .anyMatch(frame -> frame.getClassName().equals(HttpResponses.class.getName())
                  && frame.getMethodName().equals("resolve"));
      if (parked) return true;
      Thread.sleep(5);
    }
    return false;
  }
}
