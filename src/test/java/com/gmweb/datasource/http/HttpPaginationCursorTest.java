package com.gmweb.datasource.http;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.gmweb.datasource.DataContract.Field;
import com.gmweb.datasource.DataContract.HttpPagination;
import com.gmweb.datasource.PaginationBudgetFailure;
import com.gmweb.remote.RemoteHttpClient;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.OptionalInt;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.web.reactive.function.client.WebClient;
import reactor.core.publisher.Mono;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Integrity acceptance for the page/pageSize HTTP pagination adapter against an isolated local
 * test API. Every required counter-example fails with a distinct, non-complete reason; the
 * adapter never follows server-provided URLs; budgets, cancellation and per-page guard semantics
 * are exercised here before the dataset execution layer opens the factory gate.
 */
class HttpPaginationCursorTest {
  private static final HttpPagination PROTOCOL =
      new HttpPagination("data.items", "data.has_next", "data.page", "page", "page_size", 100, 10000, 1000000, 100000000, 600000);

  private HttpPaginationCursor cursor(MockPageApi api, HttpPagination protocol, Map<String, String> headers, Runnable guard) {
    RemoteHttpClient http = new RemoteHttpClient(WebClient.builder(), 0, 1, 5000, "", true);
    return new HttpPaginationCursor(http, api.urlPrefix(), headers, "", protocol, Duration.ofSeconds(5), guard);
  }

  private List<Map<String, Object>> readRows(HttpPaginationCursor cursor, int count) throws Exception {
    List<Map<String, Object>> rows = new ArrayList<>();
    for (int index = 0; index < count; index++) rows.add(cursor.next());
    return rows;
  }

  private List<Map<String, Object>> drain(HttpPaginationCursor cursor) throws Exception {
    List<Map<String, Object>> rows = new ArrayList<>();
    Map<String, Object> row;
    while ((row = cursor.next()) != null) rows.add(row);
    return rows;
  }

  /** A mocked HTTP source: the Nth subscription answers with the scripted response. */
  private RemoteHttpClient monoHttp(java.util.function.IntFunction<RemoteHttpClient.ControlledGet> script) {
    RemoteHttpClient http = mock(RemoteHttpClient.class);
    AtomicInteger subscriptions = new AtomicInteger();
    when(http.getControlled(anyString(), anyMap(), any(Duration.class)))
        .thenAnswer(call -> Mono.just(script.apply(subscriptions.incrementAndGet())));
    return http;
  }

  /** Single-row page body padded with filler inside the row name to an exact byte size. */
  private static String jsonBody(boolean hasNext, int page, int targetBytes) {
    String prefix = "{\"data\":{\"items\":[{\"id\":" + page + ",\"name\":\"row-" + page;
    String suffix = "\"}],\"has_next\":" + hasNext + ",\"page\":" + page + "}}";
    int pad = targetBytes - prefix.length() - suffix.length();
    if (pad < 0) throw new IllegalArgumentException("fixture target too small");
    return prefix + "x".repeat(pad) + suffix;
  }

  private static byte[] bytes(byte[] value) { return value; }

  private static byte[] bytes(String value) { return value.getBytes(StandardCharsets.UTF_8); }

  @Test
  void readsAll425RowsAcrossPagesWithoutDuplicatesOrGaps() throws Exception {
    try (MockPageApi api = new MockPageApi(script -> {})) {
      HttpPaginationCursor cursor = cursor(api, PROTOCOL, Map.of(), null);
      List<Map<String, Object>> rows = drain(cursor);
      assertThat(rows).hasSize(425);
      assertThat(rows.stream().map(row -> row.get("id")).distinct().count()).isEqualTo(425);
      assertThat(rows.stream().mapToInt(row -> ((Number) row.get("id")).intValue()).min()).isEqualTo(OptionalInt.of(1));
      assertThat(rows.stream().mapToInt(row -> ((Number) row.get("id")).intValue()).max()).isEqualTo(OptionalInt.of(425));
      assertThat(api.paths()).hasSize(5);
      assertThat(cursor.consistency()).contains("HTTP");
      assertThat(cursor.fields()).extracting(Field::name).containsExactly("id", "name");
    }
  }

  @Test
  void exactFullPageEndsOnlyWhenTheEndMarkerConfirmsIt() throws Exception {
    try (MockPageApi api = new MockPageApi(script -> script.totalRows = 400)) {
      List<Map<String, Object>> rows = drain(cursor(api, PROTOCOL, Map.of(), null));
      assertThat(rows).hasSize(400);
      assertThat(api.paths()).hasSize(4); // page 4 is full (100 rows) yet ended by has_next=false, not by page length
    }
  }

  @Test
  void emptyPageWithNextFailsAsProtocolViolation() throws Exception {
    try (MockPageApi api = new MockPageApi(script -> {
      script.totalRows = 150;
      script.emptyPageWithNext = true;
    })) {
      HttpPaginationCursor cursor = cursor(api, PROTOCOL, Map.of(), null);
      readRows(cursor, 100); // page 1 is fine
      assertThatThrownBy(cursor::next)
          .isInstanceOf(IllegalArgumentException.class)
          .hasMessageContaining("空页但声明还有下一页");
      assertThat(api.paths()).hasSize(2);
    }
  }

  @Test
  void duplicatePageContentFailsAsNonAdvancingPagination() throws Exception {
    try (MockPageApi api = new MockPageApi(script -> {
      script.totalRows = 250;
      script.duplicatePage = true;
    })) {
      HttpPaginationCursor cursor = cursor(api, PROTOCOL, Map.of(), null);
      readRows(cursor, 100); // page 1 is fine
      assertThatThrownBy(cursor::next)
          .isInstanceOf(IllegalArgumentException.class)
          .hasMessageContaining("重复页面");
    }
  }

  @Test
  void stalePageEchoFailsAsStuckPagination() throws Exception {
    try (MockPageApi api = new MockPageApi(script -> {
      script.totalRows = 250;
      script.staleEcho = true;
    })) {
      HttpPaginationCursor cursor = cursor(api, PROTOCOL, Map.of(), null);
      readRows(cursor, 100);
      assertThatThrownBy(cursor::next)
          .isInstanceOf(IllegalArgumentException.class)
          .hasMessageContaining("页标与请求页标不一致");
    }
  }

  @Test
  void secondPageServerFailureFailsAfterBoundedRetries() throws Exception {
    try (MockPageApi api = new MockPageApi(script -> script.failOnPage = 2)) {
      HttpPaginationCursor cursor = cursor(api, PROTOCOL, Map.of(), null);
      readRows(cursor, 100);
      assertThatThrownBy(cursor::next)
          .isInstanceOf(IllegalArgumentException.class)
          .hasMessageContaining("远端服务暂时不可用（HTTP 500）");
      assertThat(api.requestsForPage(2)).isEqualTo(3); // one request plus the two bounded 5xx retries
    }
  }

  @Test
  void authenticationFailureNeverRetries() throws Exception {
    try (MockPageApi api = new MockPageApi(script -> script.requiredAuthorization = "Bearer right")) {
      // the cursor reads the first page eagerly, so the 401 surfaces at construction time
      assertThatThrownBy(() -> cursor(api, PROTOCOL, Map.of("Authorization", "Bearer wrong"), null))
          .isInstanceOf(IllegalArgumentException.class)
          .hasMessageContaining("认证失败不重试");
      assertThat(api.paths()).hasSize(1);
    }
  }

  @Test
  void rateLimitRetriesAreBoundedAndHonorTheCappedRetryAfter() throws Exception {
    try (MockPageApi api = new MockPageApi(script -> {
      script.rateLimitOnPage = 2;
      script.rateLimitTimes = 2;
      script.retryAfter = "0";
    })) {
      HttpPaginationCursor cursor = cursor(api, PROTOCOL, Map.of(), null);
      assertThat(drain(cursor)).hasSize(425); // two capped 429 retries on page 2, then success
      assertThat(api.requestsForPage(2)).isEqualTo(3);
    }
    try (MockPageApi limited = new MockPageApi(script -> {
      script.rateLimitOnPage = 1;
      script.rateLimitTimes = 99;
      script.retryAfter = "0";
    })) {
      // the exhausted 429 retries surface at construction time (first page is read eagerly)
      assertThatThrownBy(() -> cursor(limited, PROTOCOL, Map.of(), null))
          .isInstanceOf(IllegalArgumentException.class)
          .hasMessageContaining("限流（HTTP 429）");
      assertThat(limited.requestsForPage(1)).isEqualTo(4); // one request plus three bounded 429 retries
    }
    assertThat(HttpPaginationCursor.retryAfterMs("9999")).isEqualTo(30_000);
    assertThat(HttpPaginationCursor.retryAfterMs("0")).isZero();
    assertThat(HttpPaginationCursor.retryAfterMs(null)).isEqualTo(1_000);
    assertThat(HttpPaginationCursor.retryAfterMs("invalid")).isEqualTo(1_000);
  }

  @Test
  void requestBudgetFailsBeforeExtraRequests() throws Exception {
    try (MockPageApi api = new MockPageApi(script -> {})) {
      HttpPagination tight = new HttpPagination("data.items", "data.has_next", "data.page", "page", "page_size", 100, 3, 1000000, 100000000, 600000);
      HttpPaginationCursor cursor = cursor(api, tight, Map.of(), null);
      assertThat(readRows(cursor, 300)).hasSize(300);
      assertThatThrownBy(cursor::next)
          .isInstanceOf(PaginationBudgetFailure.class)
          .hasMessageContaining("超过总请求数预算");
      assertThat(api.paths()).hasSize(3);
    }
  }

  @Test
  void rowBudgetStopsBeforeFetchingMoreWhenMoreIsDeclared() throws Exception {
    try (MockPageApi api = new MockPageApi(script -> {})) {
      HttpPagination tight = new HttpPagination("data.items", "data.has_next", "data.page", "page", "page_size", 100, 10000, 300, 100000000, 600000);
      HttpPaginationCursor cursor = cursor(api, tight, Map.of(), null);
      assertThat(readRows(cursor, 300)).hasSize(300);
      assertThatThrownBy(cursor::next)
          .isInstanceOf(PaginationBudgetFailure.class)
          .hasMessageContaining("已达总行数预算");
      assertThat(api.paths()).hasSize(3); // page 4 is never requested once the budget is reached
    }
  }

  @Test
  void byteBudgetFailsWhenCumulativeResponsesExceedTheLimit() throws Exception {
    try (MockPageApi api = new MockPageApi(script -> {})) {
      HttpPagination tight = new HttpPagination("data.items", "data.has_next", "data.page", "page", "page_size", 100, 10000, 1000000, 2048, 600000);
      // the cumulative byte check runs right after the first page is received (eager read)
      assertThatThrownBy(() -> cursor(api, tight, Map.of(), null))
          .isInstanceOf(PaginationBudgetFailure.class)
          .hasMessageContaining("超过总字节数预算");
      assertThat(api.paths()).hasSize(1);
    }
  }

  /**
   * H03-EXPORT-BYTES-01: every received response body — success, 429 and 5xx alike — counts
   * exactly once toward the byte budget. A budget-crossing error response fails immediately and
   * never reaches a retry; cumulative successes at exactly the budget still complete.
   */
  @Test
  void everyReceivedResponseCountsExactlyOnceTowardTheByteBudget() throws Exception {
    HttpPagination tight = new HttpPagination("data.items", "data.has_next", "data.page", "page", "page_size", 100, 10000, 1000000, 1024, 600000);
    // success (600) + rate-limited error (300) + final success (124) == exactly 1024: allowed
    RemoteHttpClient exact = monoHttp(subscription -> switch (subscription) {
      case 1 -> new RemoteHttpClient.ControlledGet(200, null, bytes(jsonBody(true, 1, 600)));
      case 2 -> new RemoteHttpClient.ControlledGet(429, "0", bytes(jsonBody(true, 0, 300)));
      default -> new RemoteHttpClient.ControlledGet(200, null, bytes(jsonBody(false, 2, 124)));
    });
    HttpPaginationCursor exactCursor =
        new HttpPaginationCursor(exact, "https://example.invalid/players", Map.of(), "", tight, Duration.ofSeconds(30), null);
    assertThat(drain(exactCursor)).hasSize(2); // the error body counted once and the read completed

    // one byte more across the same three responses fails before the last page is absorbed
    RemoteHttpClient over = monoHttp(subscription -> switch (subscription) {
      case 1 -> new RemoteHttpClient.ControlledGet(200, null, bytes(jsonBody(true, 1, 600)));
      case 2 -> new RemoteHttpClient.ControlledGet(429, "0", bytes(jsonBody(true, 0, 300)));
      default -> new RemoteHttpClient.ControlledGet(200, null, bytes(jsonBody(false, 2, 125)));
    });
    HttpPaginationCursor overCursor =
        new HttpPaginationCursor(over, "https://example.invalid/players", Map.of(), "", tight, Duration.ofSeconds(30), null);
    assertThat(overCursor.next()).isNotNull(); // the buffered page-1 row is a historical batch
    assertThatThrownBy(overCursor::next) // fetching page 2 crosses the budget
        .isInstanceOf(PaginationBudgetFailure.class)
        .hasMessageContaining("超过总字节数预算");
    assertThat(overCursor.confirmsCompleteRead()).isFalse();

    // an oversized 429 body fails immediately: no backoff, no retry subscription
    AtomicInteger subscriptions = new AtomicInteger();
    RemoteHttpClient oversized = mock(RemoteHttpClient.class);
    when(oversized.getControlled(anyString(), anyMap(), any(Duration.class))).thenAnswer(call -> {
      int number = subscriptions.incrementAndGet();
      if (number == 1)
        return Mono.just(new RemoteHttpClient.ControlledGet(200, null, bytes(jsonBody(true, 1, 600))));
      return Mono.just(new RemoteHttpClient.ControlledGet(429, "0", bytes(new byte[2048])));
    });
    HttpPaginationCursor oversizedCursor =
        new HttpPaginationCursor(oversized, "https://example.invalid/players", Map.of(), "", tight, Duration.ofSeconds(30), null);
    assertThat(oversizedCursor.next()).isNotNull(); // buffered page-1 row
    assertThatThrownBy(oversizedCursor::next) // the oversized 429 body fails the next fetch
        .isInstanceOf(PaginationBudgetFailure.class)
        .hasMessageContaining("超过总字节数预算");
    assertThat(subscriptions.get()).as("no retry after the error body exceeded the budget").isEqualTo(2);
  }

  /** Lossless page-echo equality (H03-EXPORT-ECHO-01) — unit-level rules. */
  @Test
  void pageEchoMustBeALosslessIntegerMatch() {
    assertThat(HttpPaginationCursor.pageEchoMatches(1, 1)).isTrue();
    assertThat(HttpPaginationCursor.pageEchoMatches(1L, 1)).isTrue();
    assertThat(HttpPaginationCursor.pageEchoMatches(1.0d, 1)).isTrue(); // documented: exactly integral value
    assertThat(HttpPaginationCursor.pageEchoMatches(1e0d, 1)).isTrue();
    assertThat(HttpPaginationCursor.pageEchoMatches(2.0d, 1)).isFalse();
    assertThat(HttpPaginationCursor.pageEchoMatches(1.5d, 1)).isFalse();
    assertThat(HttpPaginationCursor.pageEchoMatches(4294967297L, 1)).isFalse();
    assertThat(HttpPaginationCursor.pageEchoMatches(new BigInteger("99999999999999999999"), 1)).isFalse();
    assertThat(HttpPaginationCursor.pageEchoMatches(1e20d, 1)).isFalse();
    assertThat(HttpPaginationCursor.pageEchoMatches(Double.NaN, 1)).isFalse();
    assertThat(HttpPaginationCursor.pageEchoMatches(Double.POSITIVE_INFINITY, 1)).isFalse();
    assertThat(HttpPaginationCursor.pageEchoMatches("1", 1)).isFalse();
    assertThat(HttpPaginationCursor.pageEchoMatches(null, 1)).isFalse();
    assertThat(HttpPaginationCursor.pageEchoMatches(2, 1)).isFalse();
    // exact-numeric representations (as produced by the echo's dedicated parser)
    assertThat(HttpPaginationCursor.pageEchoMatches(new BigDecimal("1.0"), 1)).isTrue();
    assertThat(HttpPaginationCursor.pageEchoMatches(new BigDecimal("1.0000000000000001"), 1)).isFalse();
    assertThat(HttpPaginationCursor.pageEchoMatches(new BigDecimal("0.99999999999999999"), 1)).isFalse();
  }

  /**
   * H03-EXPORT-ECHO-01: high-precision neighbours of the requested page must be rejected from
   * the raw JSON text through the real parsing path — the default parse would round each of
   * these to the double 1.0 and wrongly confirm the page.
   */
  @ParameterizedTest
  @ValueSource(strings = {"1.0000000000000001", "0.99999999999999999", "1.0000000000000001e0"})
  void highPrecisionPageEchoNeighboursFailFromTheRawJson(String echo) throws Exception {
    try (MockPageApi api = new MockPageApi(script -> {
      script.totalRows = 1;
      script.echoOverride = echo;
    })) {
      assertThatThrownBy(() -> cursor(api, PROTOCOL, Map.of(), null))
          .isInstanceOf(IllegalArgumentException.class)
          .hasMessageContaining("页标与请求页标不一致");
    }
  }

  /** NaN and infinite literals are not valid JSON numbers: the parser itself rejects them. */
  @ParameterizedTest
  @ValueSource(strings = {"NaN", "Infinity", "-Infinity"})
  void nonNumericJsonLiteralsFailAsInvalidJson(String echo) throws Exception {
    try (MockPageApi api = new MockPageApi(script -> {
      script.totalRows = 1;
      script.echoOverride = echo;
    })) {
      assertThatThrownBy(() -> cursor(api, PROTOCOL, Map.of(), null))
          .isInstanceOf(IllegalArgumentException.class)
          .hasMessageContaining("不是有效的 JSON");
    }
  }

  /** A binding without a registered page echo works even when the response carries no echo. */
  @Test
  void unregisteredPageEchoMayBeOmittedEntirely() throws Exception {
    try (MockPageApi api = new MockPageApi(script -> {
      script.totalRows = 1;
      script.omitEcho = true;
    })) {
      HttpPagination noEcho =
          new HttpPagination("data.items", "data.has_next", null, "page", "page_size", 100, 10000, 1000000, 100000000, 600000);
      assertThat(drain(cursor(api, noEcho, Map.of(), null))).hasSize(1);
    }
  }

  /** Fractional, out-of-range and non-numeric echoes are all rejected at the cursor. */
  @ParameterizedTest
  @ValueSource(strings = {"1.5", "4294967297", "\"1\""})
  void nonIntegerOrNonNumericPageEchoFailsAsStuckPagination(String echo) throws Exception {
    try (MockPageApi api = new MockPageApi(script -> {
      script.totalRows = 1;
      script.echoOverride = echo;
    })) {
      assertThatThrownBy(() -> cursor(api, PROTOCOL, Map.of(), null))
          .isInstanceOf(IllegalArgumentException.class)
          .hasMessageContaining("页标与请求页标不一致");
    }
  }

  /** A registered echo field must actually be present. */
  @Test
  void missingPageEchoFailsWhenTheEchoFieldIsRegistered() throws Exception {
    try (MockPageApi api = new MockPageApi(script -> {
      script.totalRows = 1;
      script.omitEcho = true;
    })) {
      assertThatThrownBy(() -> cursor(api, PROTOCOL, Map.of(), null))
          .isInstanceOf(IllegalArgumentException.class)
          .hasMessageContaining("页标与请求页标不一致");
    }
  }

  /** Documented rule: decimal or scientific notation whose value is exactly the integer is legal. */
  @ParameterizedTest
  @ValueSource(strings = {"1.0", "1e0"})
  void exactlyIntegralEchoValuesAreLegalIntegerEchoes(String echo) throws Exception {
    try (MockPageApi api = new MockPageApi(script -> {
      script.totalRows = 1;
      script.echoOverride = echo;
    })) {
      assertThat(drain(cursor(api, PROTOCOL, Map.of(), null))).hasSize(1);
    }
  }

  /**
   * Hard-deadline contract (H03-EXPORT-DURATION-01): a page response that arrives after the shared
   * wall-clock budget is never delivered, buffered or confirmed — the read fails incompletely and
   * zero further requests leave, even though the response did arrive within the page timeout.
   */
  @Test
  void timeBudgetFailsWhenElapsedExceedsTheLimit() throws Exception {
    try (MockPageApi api = new MockPageApi(script -> script.delayMs = 1100)) {
      HttpPagination tight = new HttpPagination("data.items", "data.has_next", "data.page", "page", "page_size", 100, 10000, 1000000, 100000000, 1000);
      assertThatThrownBy(() -> cursor(api, tight, Map.of(), null)) // the eager first page crosses the deadline
          .isInstanceOf(PaginationBudgetFailure.class)
          .hasMessageContaining("超过总耗时预算");
      assertThat(api.paths()).hasSize(1); // budget exhausted: zero further requests
    }
  }

  /** A final page whose response crosses the deadline is rejected even though hasNext=false. */
  @Test
  void lateFinalPageIsRejectedAtTheSharedDeadlineEvenWithHasNextFalse() throws Exception {
    try (MockPageApi api = new MockPageApi(script -> {
      script.totalRows = 150;
      script.delayOnPage = 2;
      script.delayOnPageMs = 1500;
    })) {
      HttpPagination tight = new HttpPagination("data.items", "data.has_next", "data.page", "page", "page_size", 100, 10000, 1000000, 100000000, 1000);
      HttpPaginationCursor cursor = cursor(api, tight, Map.of(), null);
      assertThat(readRows(cursor, 100)).hasSize(100); // page 1 arrived within the budget
      assertThatThrownBy(cursor::next) // the late final page is never absorbed or confirmed
          .isInstanceOf(PaginationBudgetFailure.class)
          .hasMessageContaining("超过总耗时预算");
      assertThat(api.requestsForPage(2)).isEqualTo(1); // no retry after the deadline
      assertThat(api.requestsForPage(3)).isZero();
      assertThat(cursor.confirmsCompleteRead()).isFalse(); // a late end marker proves nothing
    }
  }

  /** A final page arriving inside the budget still completes the read: the deadline is per read, not per request. */
  @Test
  void finalPageArrivingWithinTheBudgetStillCompletesTheRead() throws Exception {
    try (MockPageApi api = new MockPageApi(script -> {
      script.totalRows = 150;
      script.delayOnPage = 2;
      script.delayOnPageMs = 600;
    })) {
      HttpPagination budget = new HttpPagination("data.items", "data.has_next", "data.page", "page", "page_size", 100, 10000, 1000000, 100000000, 1000);
      HttpPaginationCursor cursor = cursor(api, budget, Map.of(), null);
      assertThat(drain(cursor)).hasSize(150);
      assertThat(cursor.confirmsCompleteRead()).isTrue();
      assertThat(api.requestsForPage(2)).isEqualTo(1);
    }
  }

  /**
   * Retry backoff is capped by the remaining shared budget: a 5xx delay or a long Retry-After can
   * never park the reader past the deadline, and the retry itself never leaves afterwards.
   */
  @Test
  void retryBackoffCannotOutliveTheSharedDurationBudget() throws Exception {
    try (MockPageApi api = new MockPageApi(script -> {
      script.totalRows = 150;
      script.delayOnPage = 1;
      script.delayOnPageMs = 1800;
      script.failOnPage = 2;
      script.failStatus = 503;
    })) {
      HttpPagination tight = new HttpPagination("data.items", "data.has_next", "data.page", "page", "page_size", 100, 10000, 1000000, 100000000, 2000);
      HttpPaginationCursor cursor = cursor(api, tight, Map.of(), null);
      assertThat(readRows(cursor, 100)).hasSize(100); // page 1 finished inside the budget
      long started = System.currentTimeMillis();
      assertThatThrownBy(cursor::next)
          .isInstanceOf(PaginationBudgetFailure.class)
          .hasMessageContaining("超过总耗时预算");
      assertThat(System.currentTimeMillis() - started)
          .as("the backoff was capped by the remaining budget instead of the full delay")
          .isLessThan(2000);
      assertThat(api.requestsForPage(2)).isEqualTo(1); // the retry never subscribed
    }
    try (MockPageApi limited = new MockPageApi(script -> {
      script.totalRows = 150;
      script.delayOnPage = 1;
      script.delayOnPageMs = 1800;
      script.rateLimitOnPage = 2;
      script.rateLimitTimes = 99;
      script.retryAfter = "30"; // a 30s Retry-After is capped the same way
    })) {
      HttpPagination tight = new HttpPagination("data.items", "data.has_next", "data.page", "page", "page_size", 100, 10000, 1000000, 100000000, 2000);
      HttpPaginationCursor cursor = cursor(limited, tight, Map.of(), null);
      assertThat(readRows(cursor, 100)).hasSize(100);
      assertThatThrownBy(cursor::next)
          .isInstanceOf(PaginationBudgetFailure.class)
          .hasMessageContaining("超过总耗时预算");
      assertThat(limited.requestsForPage(2)).isEqualTo(1);
    }
  }

  @ParameterizedTest
  @ValueSource(ints = {429, 503})
  void budgetLimitedBackoffStopsEvenWhenTheWallClockDoesNotAdvance(int status) {
    String url = "https://example.invalid/players";
    Clock fixedClock = Clock.fixed(Instant.EPOCH, ZoneOffset.UTC);
    RemoteHttpClient http = monoHttp(subscription -> new RemoteHttpClient.ControlledGet(status, "30", new byte[0]));
    HttpPaginationTransport transport =
        new HttpPaginationTransport(http, url, Map.of(), Duration.ofSeconds(1), null, 10, 1024, 20, fixedClock);

    assertThatThrownBy(() -> transport.fetch(url))
        .isInstanceOf(PaginationBudgetFailure.class)
        .hasMessageContaining("超过总耗时预算");
    assertThat(transport.requestsUsed()).isEqualTo(1);
  }

  /**
   * H03-EXPORT-DURATION-01 (deterministic): the final page's response arrives inside the budget,
   * but processing it crosses the shared deadline — the eager first page IS the final page here.
   * The response must never be committed: no row, no end confirmation, trusted budget reason.
   */
  @Test
  void deadlineCrossedWhileProcessingTheFinalPageCommitsNothing() throws Exception {
    try (MockPageApi api = new MockPageApi(script -> script.totalRows = 1);
        HttpProcessingPause pause = HttpProcessingPause.insideFieldInference(1500)) {
      HttpPagination tight = new HttpPagination("data.items", "data.has_next", "data.page", "page", "page_size", 100, 10000, 1000000, 100000000, 1000);
      assertThatThrownBy(() -> cursor(api, tight, Map.of(), null))
          .isInstanceOf(PaginationBudgetFailure.class)
          .hasMessageContaining("超过总耗时预算");
      assertThat(api.requestsForPage(2)).isZero();
    }
  }

  /**
   * H03-EXPORT-DURATION-01: a later final page whose processing crosses the deadline commits
   * nothing and confirms nothing. Rows committed inside the budget stay delivered historical
   * batches; the late page delivers no row, earns no completeness proof and no further page is
   * requested after the breach.
   */
  @Test
  void deadlineCrossedWhileProcessingALaterFinalPageKeepsHistoryAndConfirmsNothing() throws Exception {
    try (MockPageApi api = new MockPageApi(script -> script.totalRows = 150);
        HttpProcessingPause pause = HttpProcessingPause.onEndMarkerResolution(2, "data.has_next", 1500)) {
      HttpPagination tight = new HttpPagination("data.items", "data.has_next", "data.page", "page", "page_size", 100, 10000, 1000000, 100000000, 1000);
      HttpPaginationCursor cursor = cursor(api, tight, Map.of(), null);
      assertThat(readRows(cursor, 100)).hasSize(100); // page 1 committed inside the budget
      assertThatThrownBy(cursor::next) // page 2's processing crosses the deadline
          .isInstanceOf(PaginationBudgetFailure.class)
          .hasMessageContaining("超过总耗时预算");
      assertThat(cursor.confirmsCompleteRead()).isFalse(); // the late end marker proves nothing
      assertThat(api.requestsForPage(3)).isZero(); // zero further requests after the breach
    }
  }

  /** A processing pause that stays inside the budget is not a breach: the read completes normally. */
  @Test
  void processingPauseWithinTheBudgetStillCompletesTheRead() throws Exception {
    try (MockPageApi api = new MockPageApi(script -> script.totalRows = 150);
        HttpProcessingPause pause = HttpProcessingPause.insideFieldInference(200)) {
      HttpPaginationCursor cursor = cursor(api, PROTOCOL, Map.of(), null);
      assertThat(drain(cursor)).hasSize(150);
      assertThat(cursor.confirmsCompleteRead()).isTrue();
      assertThat(api.requestsForPage(2)).isEqualTo(1);
    }
  }

  @Test
  void closeCancelsFurtherReadsAndIsIdempotent() throws Exception {
    try (MockPageApi api = new MockPageApi(script -> {})) {
      HttpPaginationCursor cursor = cursor(api, PROTOCOL, Map.of(), null);
      assertThat(cursor.next()).isNotNull();
      cursor.close();
      cursor.close();
      assertThatThrownBy(cursor::next)
          .isInstanceOf(IllegalStateException.class)
          .hasMessageContaining("查询会话已关闭");
    }
  }

  @Test
  void closeFromAnotherThreadCancelsAnInFlightPageRequestWithinABoundedTime() throws Exception {
    try (MockPageApi api = new MockPageApi(script -> {
      script.delayOnPage = 2;
      script.delayOnPageMs = 30_000;
      script.delayRelease = new CountDownLatch(1);
    })) {
      // long page timeout so only an explicit close can end the in-flight request
      RemoteHttpClient http = new RemoteHttpClient(WebClient.builder(), 0, 1, 30_000, "", true);
      HttpPaginationCursor cursor =
          new HttpPaginationCursor(http, api.urlPrefix(), Map.of(), "", PROTOCOL, Duration.ofSeconds(30), null);
      assertThat(readRows(cursor, 100)).hasSize(100); // page 1 done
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
      });
      reader.start();
      try {
        assertThat(waitUntilPageRequested(api, 2)).as("page 2 request observed").isTrue();
        cursor.close(); // must not wait for the blocked page; cancels the in-flight request
        assertThat(readerDone.await(2, TimeUnit.SECONDS))
            .as("reader freed by cancellation within the bounded wait")
            .isTrue();
        assertThat(failure.get()).isInstanceOf(IllegalStateException.class);
        assertThat(failure.get().getMessage()).matches(".*(查询已取消|查询会话已关闭).*");
        assertThatThrownBy(cursor::next) // subsequent reads fail clearly
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("查询会话已关闭");
      } finally {
        cursor.close();
        api.releaseDelayedResponses();
        api.awaitQuiesce(5_000);
      }
    }
  }

  @Test
  void pageTimeoutFailsWithoutPublishingRowsAndIsNotRetried() throws Exception {
    try (MockPageApi api = new MockPageApi(script -> {
      script.delayOnPage = 2;
      script.delayOnPageMs = 5_000;
    })) {
      RemoteHttpClient http = new RemoteHttpClient(WebClient.builder(), 0, 1, 30_000, "", true);
      HttpPaginationCursor cursor =
          new HttpPaginationCursor(http, api.urlPrefix(), Map.of(), "", PROTOCOL, Duration.ofMillis(500), null);
      assertThat(readRows(cursor, 100)).hasSize(100);
      assertThatThrownBy(cursor::next)
          .isInstanceOf(IllegalArgumentException.class)
          .hasMessageContaining("API 响应超时");
      assertThat(api.requestsForPage(2)).isEqualTo(1); // timeout is never retried
      assertThat(api.requestsForPage(3)).isZero(); // and no further page is requested
    }
  }

  @Test
  void closeRacingASuccessfulPageResponseProducesASingleTerminalState() throws Exception {
    try (MockPageApi api = new MockPageApi(script -> {
      script.delayOnPage = 2;
      script.delayOnPageMs = 300; // success is possible but close fires right after the request
    })) {
      RemoteHttpClient http = new RemoteHttpClient(WebClient.builder(), 0, 1, 30_000, "", true);
      HttpPaginationCursor cursor =
          new HttpPaginationCursor(http, api.urlPrefix(), Map.of(), "", PROTOCOL, Duration.ofSeconds(30), null);
      assertThat(readRows(cursor, 100)).hasSize(100);
      CountDownLatch readerDone = new CountDownLatch(1);
      AtomicReference<Throwable> failure = new AtomicReference<>();
      Thread reader = new Thread(() -> {
        try {
          if (cursor.next() != null) return; // success raced ahead of close: an allowed terminal state
          failure.set(new AssertionError("neither a row nor a failure was published"));
        } catch (Throwable possible) {
          failure.set(possible); // cancellation won the race: the other allowed terminal state
        } finally {
          readerDone.countDown();
        }
      });
      reader.start();
      assertThat(waitUntilPageRequested(api, 2)).isTrue();
      cursor.close();
      assertThat(readerDone.await(5, TimeUnit.SECONDS)).isTrue();
      // exactly one terminal state: either one row was published before the close took effect,
      // or the read failed — never both, never a silent hang
      if (failure.get() != null) assertThat(failure.get()).isInstanceOf(IllegalStateException.class);
      assertThatThrownBy(cursor::next) // after close every read fails, whatever the race outcome
          .isInstanceOf(IllegalStateException.class)
          .hasMessageContaining("查询会话已关闭");
      cursor.close(); // idempotent
    }
  }

  // -------------------------------------------------------------------------
  // H03-GATE-REPAIR / D02 (H03-CANCEL-01 + retry-boundary policy review):
  // close must wake a parked retry backoff, must prevent any further GET
  // subscription after the terminal state, and the two race orders (close
  // first vs success first) must be distinguished explicitly. Every retry —
  // 429 or 5xx — must re-run the guard before its subscription. These tests
  // use a fully controlled Mono source; no real network is involved.
  // -------------------------------------------------------------------------

  private static final String PAGE_ONE_BODY = "{\"data\":{\"items\":[{\"id\":1}],\"has_next\":true,\"page\":1}}";
  private static final String PAGE_TWO_BODY = "{\"data\":{\"items\":[{\"id\":2}],\"has_next\":false,\"page\":2}}";

  @Test
  void closeDuring429BackoffWakesTheReaderAndNeverSubscribesAgain() throws Exception {
    RemoteHttpClient http = mock(RemoteHttpClient.class);
    AtomicInteger subscriptions = new AtomicInteger();
    when(http.getControlled(anyString(), anyMap(), any(Duration.class))).thenAnswer(call -> Mono.defer(() -> {
      int number = subscriptions.incrementAndGet();
      if (number == 2) return Mono.just(new RemoteHttpClient.ControlledGet(429, "3", new byte[0]));
      String body = number == 1 ? PAGE_ONE_BODY : PAGE_TWO_BODY;
      return Mono.just(new RemoteHttpClient.ControlledGet(200, null, body.getBytes(StandardCharsets.UTF_8)));
    }));
    HttpPaginationCursor cursor = new HttpPaginationCursor(
        http, "https://example.invalid/players", Map.of(), "", PROTOCOL, Duration.ofSeconds(30), null);
    assertThat(cursor.next()).containsEntry("id", 1); // page 1 answered before the reader starts
    ReaderResult reader = readNextOn(cursor, "h03-d02-429-backoff");
    try {
      assertThat(waitUntilParkedInRetrySleep(reader.thread()))
          .as("reader parked in the 429 Retry-After backoff").isTrue();
      assertThat(subscriptions.get()).isEqualTo(2);
      cursor.close(); // must wake the 3s backoff instead of sleeping it out
      assertThat(reader.done().await(300, TimeUnit.MILLISECONDS))
          .as("close wakes the backoff waiter promptly").isTrue();
      assertThat(subscriptions.get()).as("no subscription may follow a finished close").isEqualTo(2);
      assertThat(reader.failure().get()).isInstanceOf(IllegalStateException.class);
    } finally {
      shutdownReader(cursor, reader);
    }
  }

  @Test
  void closeDuring5xxBackoffPreventsTheRetrySubscription() throws Exception {
    RemoteHttpClient http = mock(RemoteHttpClient.class);
    AtomicInteger subscriptions = new AtomicInteger();
    when(http.getControlled(anyString(), anyMap(), any(Duration.class))).thenAnswer(call -> Mono.defer(() -> {
      int number = subscriptions.incrementAndGet();
      if (number == 2) return Mono.just(new RemoteHttpClient.ControlledGet(503, null, new byte[0]));
      String body = number == 1 ? PAGE_ONE_BODY : PAGE_TWO_BODY;
      return Mono.just(new RemoteHttpClient.ControlledGet(200, null, body.getBytes(StandardCharsets.UTF_8)));
    }));
    HttpPaginationCursor cursor = new HttpPaginationCursor(
        http, "https://example.invalid/players", Map.of(), "", PROTOCOL, Duration.ofSeconds(30), null);
    assertThat(cursor.next()).containsEntry("id", 1);
    ReaderResult reader = readNextOn(cursor, "h03-d02-5xx-backoff");
    try {
      assertThat(waitUntilParkedInRetrySleep(reader.thread()))
          .as("reader parked in the fixed 5xx backoff").isTrue();
      assertThat(subscriptions.get()).isEqualTo(2);
      cursor.close();
      assertThat(reader.done().await(2, TimeUnit.SECONDS)).isTrue();
      assertThat(subscriptions.get()).as("a cancelled 5xx retry never subscribes").isEqualTo(2);
      assertThat(reader.failure().get()).isInstanceOf(IllegalStateException.class);
    } finally {
      shutdownReader(cursor, reader);
    }
  }

  @Test
  void policyChangeDuring5xxBackoffPreventsTheRetrySubscription() throws Exception {
    RemoteHttpClient http = mock(RemoteHttpClient.class);
    AtomicBoolean tightened = new AtomicBoolean();
    AtomicInteger subscriptions = new AtomicInteger();
    when(http.getControlled(anyString(), anyMap(), any(Duration.class))).thenAnswer(call -> Mono.defer(() -> {
      int number = subscriptions.incrementAndGet();
      if (number == 2) return Mono.just(new RemoteHttpClient.ControlledGet(503, null, new byte[0]));
      String body = number == 1 ? PAGE_ONE_BODY : PAGE_TWO_BODY;
      return Mono.just(new RemoteHttpClient.ControlledGet(200, null, body.getBytes(StandardCharsets.UTF_8)));
    }));
    HttpPaginationCursor cursor = new HttpPaginationCursor(
        http, "https://example.invalid/players", Map.of(), "", PROTOCOL, Duration.ofSeconds(30),
        () -> {
          if (tightened.get()) throw new IllegalStateException("字段权限或脱敏规则已变化，请重新运行");
        });
    assertThat(cursor.next()).containsEntry("id", 1);
    ReaderResult reader = readNextOn(cursor, "h03-d02-5xx-policy");
    try {
      assertThat(waitUntilParkedInRetrySleep(reader.thread())).isTrue();
      assertThat(subscriptions.get()).isEqualTo(2);
      tightened.set(true); // live policy change while the 5xx backoff is running
      assertThat(reader.done().await(2, TimeUnit.SECONDS)).isTrue();
      assertThat(subscriptions.get()).as("the revoked retry must never subscribe").isEqualTo(2);
      assertThat(reader.failure().get())
          .isInstanceOf(IllegalStateException.class)
          .hasMessageContaining("字段权限或脱敏规则已变化");
    } finally {
      shutdownReader(cursor, reader);
    }
  }

  /** Close wins the race before the response completes: no publish, no retry, single terminal state. */
  @Test
  void closeBeforeTheResponseCompletesCancelsWithoutPublishingOrRetrying() throws Exception {
    RemoteHttpClient http = mock(RemoteHttpClient.class);
    AtomicInteger subscriptions = new AtomicInteger();
    CompletableFuture<RemoteHttpClient.ControlledGet> gate = new CompletableFuture<>();
    CountDownLatch subscribed = new CountDownLatch(1);
    when(http.getControlled(anyString(), anyMap(), any(Duration.class))).thenAnswer(call -> Mono.defer(() -> {
      if (subscriptions.incrementAndGet() == 1)
        return Mono.just(new RemoteHttpClient.ControlledGet(200, null, PAGE_ONE_BODY.getBytes(StandardCharsets.UTF_8)));
      subscribed.countDown();
      return Mono.fromFuture(() -> gate);
    }));
    HttpPaginationCursor cursor = new HttpPaginationCursor(
        http, "https://example.invalid/players", Map.of(), "", PROTOCOL, Duration.ofSeconds(30), null);
    assertThat(cursor.next()).containsEntry("id", 1);
    ReaderResult reader = readNextOn(cursor, "h03-d02-close-first");
    try {
      assertThat(subscribed.await(2, TimeUnit.SECONDS)).isTrue();
      cursor.close(); // close lands while page 2 is still in flight
      gate.complete(new RemoteHttpClient.ControlledGet(503, null, new byte[0])); // late response must be inert
      assertThat(reader.done().await(2, TimeUnit.SECONDS)).isTrue();
      assertThat(reader.failure().get()).isInstanceOf(IllegalStateException.class);
      assertThat(reader.outcome().get()).as("a cancelled page publishes nothing").isNull();
      assertThat(subscriptions.get()).as("the late 503 never triggers a retry subscription").isEqualTo(2);
      assertThatThrownBy(cursor::next)
          .isInstanceOf(IllegalStateException.class)
          .hasMessageContaining("查询会话已关闭");
    } finally {
      shutdownReader(cursor, reader);
    }
  }

  /** Success completes before close: the row is a legitimate historical batch and stays published. */
  @Test
  void responseCompletedBeforeCloseStillPublishesItsRow() throws Exception {
    RemoteHttpClient http = mock(RemoteHttpClient.class);
    AtomicInteger subscriptions = new AtomicInteger();
    CompletableFuture<RemoteHttpClient.ControlledGet> gate = new CompletableFuture<>();
    CountDownLatch subscribed = new CountDownLatch(1);
    when(http.getControlled(anyString(), anyMap(), any(Duration.class))).thenAnswer(call -> Mono.defer(() -> {
      if (subscriptions.incrementAndGet() == 1)
        return Mono.just(new RemoteHttpClient.ControlledGet(200, null, PAGE_ONE_BODY.getBytes(StandardCharsets.UTF_8)));
      subscribed.countDown();
      return Mono.fromFuture(() -> gate);
    }));
    HttpPaginationCursor cursor = new HttpPaginationCursor(
        http, "https://example.invalid/players", Map.of(), "", PROTOCOL, Duration.ofSeconds(30), null);
    assertThat(cursor.next()).containsEntry("id", 1);
    ReaderResult reader = readNextOn(cursor, "h03-d02-success-first");
    try {
      assertThat(subscribed.await(2, TimeUnit.SECONDS)).isTrue();
      gate.complete(new RemoteHttpClient.ControlledGet(
          200, null, PAGE_TWO_BODY.getBytes(StandardCharsets.UTF_8)));
      assertThat(reader.done().await(2, TimeUnit.SECONDS)).isTrue();
      assertThat(reader.failure().get()).as("a response that completed first is not a failure").isNull();
      assertThat(reader.outcome().get())
          .as("the completed page publishes legitimately")
          .isEqualTo(Map.of("id", 2));
      cursor.close(); // only now does the terminal state arrive; the published row stays
      assertThatThrownBy(cursor::next)
          .isInstanceOf(IllegalStateException.class)
          .hasMessageContaining("查询会话已关闭");
    } finally {
      shutdownReader(cursor, reader);
    }
  }

  private record ReaderResult(
      Thread thread, CountDownLatch done, AtomicReference<Object> outcome, AtomicReference<Throwable> failure) {}

  /** Runs one {@code cursor.next()} on a dedicated thread and captures row-or-throwable. */
  private ReaderResult readNextOn(HttpPaginationCursor cursor, String name) {
    CountDownLatch done = new CountDownLatch(1);
    AtomicReference<Object> outcome = new AtomicReference<>();
    AtomicReference<Throwable> failure = new AtomicReference<>();
    Thread reader = new Thread(() -> {
      try {
        outcome.set(cursor.next());
      } catch (Throwable caught) {
        failure.set(caught);
      } finally {
        done.countDown();
      }
    }, name);
    reader.start();
    return new ReaderResult(reader, done, outcome, failure);
  }

  /** Bounded cleanup: every reader thread and cursor ends closed, interrupted at worst, and joined. */
  private void shutdownReader(HttpPaginationCursor cursor, ReaderResult reader) throws InterruptedException {
    cursor.close();
    reader.thread().interrupt();
    reader.thread().join(2000);
    assertThat(reader.thread().isAlive()).isFalse();
  }

  /**
   * Waits until the thread is parked inside the retry backoff wait (max 2s). The backoff lives in
   * the shared {@link HttpPaginationTransport} since the D05 §6 extraction; the assertion itself
   * is unchanged — only the parking location followed the code move.
   */
  private boolean waitUntilParkedInRetrySleep(Thread thread) throws InterruptedException {
    long deadline = System.currentTimeMillis() + 2_000;
    while (System.currentTimeMillis() < deadline) {
      boolean parked = thread.getState() == Thread.State.TIMED_WAITING
          && Arrays.stream(thread.getStackTrace())
              .anyMatch(frame -> frame.getClassName().equals(HttpPaginationTransport.class.getName())
                  && frame.getMethodName().equals("sleep"));
      if (parked) return true;
      Thread.sleep(5);
    }
    return false;
  }

  /** Polls until the server has recorded a request for the given page, within a bounded time. */
  private boolean waitUntilPageRequested(MockPageApi api, int page) throws InterruptedException {
    long deadline = System.currentTimeMillis() + 2_000;
    while (System.currentTimeMillis() < deadline) {
      if (api.requestsForPage(page) == 1) return true;
      Thread.sleep(10);
    }
    return api.requestsForPage(page) == 1;
  }

  // -------------------------------------------------------------------------
  // H03-HTTP-OFFSET-DESIGN-D05 §6.4 / §11.8 (R41–R43): the commit/close ordering
  // proofs for the page cursor against the shared committer observation API.
  // Both cursors commit through the same transport.admitCommit(commit, pending)
  // gate and close through the same transport.close(commit) fixed order (R44);
  // these are the page-side twins of the HttpOffsetCursorTest latch cases.
  // -------------------------------------------------------------------------

  /**
   * R41 (close wins): a page commit arriving after close completed leaves all five committer
   * states untouched — zero new rows, end markers, fingerprints or fields, and no buffer residue.
   */
  @Test
  void pageCommitArrivingAfterCloseWinsNothingAcrossAllFiveStates() throws Exception {
    try (MockPageApi api = new MockPageApi(script -> script.totalRows = 150)) {
      HttpPaginationCursor cursor = cursor(api, PROTOCOL, Map.of(), null);
      readRows(cursor, 100); // page 1 committed
      HttpCursorCommitter commit = cursor.committer();
      long rowsBefore = commit.committedRowCount();
      int fingerprintsBefore = commit.seenFingerprintCount();
      List<Field> fieldsBefore = commit.inferredFieldsOrNull();
      boolean endedBefore = commit.endMarkerConfirmed();
      CountDownLatch readerDone = new CountDownLatch(1);
      AtomicReference<Throwable> failure = new AtomicReference<>();
      Thread reader = new Thread(() -> {
        // the pause fixture is created here so the thread-local static mock applies to this thread
        try (HttpProcessingPause pause = HttpProcessingPause.onEndMarkerResolution(1, "data.has_next", 600)) {
          try {
            if (cursor.next() != null) failure.set(new AssertionError("a post-close commit must publish nothing"));
          } catch (Throwable expected) {
            failure.set(expected);
          }
        } finally {
          readerDone.countDown();
        }
      }, "h03-page-r41-close-wins");
      reader.start();
      assertThat(waitUntilParkedInProcessing(reader))
          .as("reader parked inside page-2 end-marker resolution").isTrue();
      cursor.close(); // close completes while page 2 is still being parsed
      assertThat(readerDone.await(3, TimeUnit.SECONDS)).isTrue();
      assertThat(failure.get())
          .isInstanceOf(IllegalStateException.class)
          .hasMessageContaining("查询会话已关闭");
      assertThat(commit.committedRowCount()).as("rowsRead unchanged").isEqualTo(rowsBefore);
      assertThat(commit.endMarkerConfirmed()).as("endConfirmed unchanged").isEqualTo(endedBefore);
      assertThat(commit.bufferedRowCount()).as("buffer cleared by close, no residue").isZero();
      assertThat(commit.seenFingerprintCount()).as("no new fingerprint").isEqualTo(fingerprintsBefore);
      assertThat(commit.inferredFieldsOrNull()).as("no new fields write").isSameAs(fieldsBefore);
      assertThat(api.requestsForPage(3)).as("zero later subscription").isZero();
      reader.join(2000);
    }
  }

  /** R42 (timely control, no close race): the page batch commits and delivers normally. */
  @Test
  void timelyPageCommitWithoutCloseDeliversTheBatch() throws Exception {
    try (MockPageApi api = new MockPageApi(script -> script.totalRows = 150);
        HttpProcessingPause pause = HttpProcessingPause.onEndMarkerResolution(2, "data.has_next", 200)) {
      HttpPaginationCursor cursor = cursor(api, PROTOCOL, Map.of(), null);
      readRows(cursor, 100);
      HttpCursorCommitter commit = cursor.committer();
      long rowsBefore = commit.committedRowCount();
      assertThat(cursor.next()).containsEntry("id", 101); // page 2 commits after the in-budget pause
      assertThat(commit.committedRowCount()).isEqualTo(rowsBefore + 50);
      assertThat(drain(cursor)).hasSize(49);
      assertThat(cursor.confirmsCompleteRead()).isTrue();
      assertThat(api.requestsForPage(3)).isZero();
    }
  }

  /**
   * R43 (commit wins): a fully applied page commit before close keeps its rows read,
   * fingerprints, fields and end proof; close only clears the undelivered buffer and never
   * revokes delivered historical batches.
   */
  @Test
  void pageCommitWinningBeforeCloseKeepsHistoryAndOnlyClearsTheUndeliveredBuffer() throws Exception {
    try (MockPageApi api = new MockPageApi(script -> script.totalRows = 150)) {
      HttpPaginationCursor cursor = cursor(api, PROTOCOL, Map.of(), null);
      List<Map<String, Object>> delivered = readRows(cursor, 100); // page 1: a delivered batch
      HttpCursorCommitter commit = cursor.committer();
      assertThat(cursor.next()).containsEntry("id", 101); // page 2 (final) commits, one row delivered
      assertThat(commit.committedRowCount()).isEqualTo(150);
      assertThat(commit.endMarkerConfirmed()).isTrue();
      assertThat(commit.seenFingerprintCount()).isEqualTo(2);
      assertThat(commit.bufferedRowCount()).isEqualTo(49); // committed but not yet delivered
      cursor.close();
      assertThat(commit.committedRowCount()).as("row count is history, not revoked").isEqualTo(150);
      assertThat(commit.endMarkerConfirmed()).as("end proof is history, not revoked").isTrue();
      assertThat(commit.seenFingerprintCount()).isEqualTo(2);
      assertThat(commit.bufferedRowCount()).as("only the undelivered buffer is cleared").isZero();
      assertThat(delivered).hasSize(100); // delivered historical batches stay with the caller
    }
  }

  /** Waits until the thread is parked inside the end-marker resolution pause (max 2s). */
  private boolean waitUntilParkedInProcessing(Thread thread) throws InterruptedException {
    long deadline = System.currentTimeMillis() + 2_000;
    while (System.currentTimeMillis() < deadline) {
      boolean parked = thread.getState() == Thread.State.TIMED_WAITING
          && Arrays.stream(thread.getStackTrace())
              .anyMatch(frame -> frame.getClassName().equals(HttpResponses.class.getName())
                  && frame.getMethodName().equals("resolve"));
      if (parked) return true;
      Thread.sleep(5);
    }
    return false;
  }

  @Test
  void guardRunsBeforeEveryPageAndItsFailureAbortsIncompletely() throws Exception {
    try (MockPageApi api = new MockPageApi(script -> {})) {
      AtomicInteger calls = new AtomicInteger();
      HttpPaginationCursor cursor = cursor(api, PROTOCOL, Map.of(), () -> {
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

  @Test
  void serverProvidedNextUrlsAreNeverRequested() throws Exception {
    try (MockPageApi api = new MockPageApi(script -> script.rogueNextUrl = true)) {
      List<Map<String, Object>> rows = drain(cursor(api, PROTOCOL, Map.of(), null));
      assertThat(rows).hasSize(425); // the adapter keeps following registered page numbers
      assertThat(api.paths()).allMatch(path -> path.startsWith("/players?") && !path.contains("steal"));
    }
  }

  @Test
  void malformedProtocolResponsesFailWithDistinctReasons() throws Exception {
    assertViolation(script -> script.missingHasNext = true, "无法确认结束状态");
    assertViolation(script -> script.hasNextAsString = true, "缺失或不是布尔值");
    assertViolation(script -> script.itemsAsObject = true, "不是数组");
    assertViolation(script -> script.itemAsString = true, "数据对象组成");
  }

  private void assertViolation(java.util.function.Consumer<MockPageApi.Script> script, String expectedMessage) throws Exception {
    try (MockPageApi api = new MockPageApi(script)) {
      // every scripted violation corrupts the first page, which is read eagerly at construction
      assertThatThrownBy(() -> cursor(api, PROTOCOL, Map.of(), null))
          .isInstanceOf(IllegalArgumentException.class)
          .hasMessageContaining(expectedMessage);
    }
  }
}
