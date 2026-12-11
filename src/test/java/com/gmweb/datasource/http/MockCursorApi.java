package com.gmweb.datasource.http;

import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import okhttp3.mockwebserver.Dispatcher;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;

/**
 * Isolated local cursor-pagination test API backing the cursor pagination tests; no real endpoint
 * involved (H03-HTTP-CURSOR-IMPLEMENTATION R1). The default compliant mode answers a request with
 * cursor {@code c} (no cursor parameter on the first request) by returning the next fixed-size
 * page, the next opaque token and the boolean end marker; tokens are synthetic opaque strings
 * ({@code cur-1}, {@code cur-2}, …) exactly like real vendor cursors. Each page answers
 * {@code {"data":{"items":[...],"has_next":B,"next_cursor":"..."}}} with scripted anomalies
 * (rate limits, server errors, duplicate cursors, stuck cursors, rogue next URLs, missing or
 * mistyped tokens). Request paths are recorded so tests can prove the adapter never follows
 * server-provided URLs, never sends an empty cursor and only ever writes the cursor into the
 * one registered query parameter.
 */
public final class MockCursorApi implements AutoCloseable {
  public static final class Script {
    // Fields are public so cross-package test classes can script pages.
    public int totalRows = 425;
    public int pageSize = 100;
    public String requiredAuthorization;
    /** Page numbers are 1-based, so every page script uses 0 as its "off" sentinel. */
    public int failOnPage;
    public int failStatus = 500;
    public int failTimes = Integer.MAX_VALUE;
    public int rateLimitOnPage;
    public int rateLimitTimes;
    public String retryAfter;
    /** A page returns the token that page itself consumed (stuck pagination loop). */
    public boolean stuckCursor;
    /** Page 2 and later return page 1's cursor (duplicate cursor loop). */
    public boolean duplicateCursor;
    /** Page 2 declares has_next=true but omits the next_cursor field entirely. */
    public boolean missingNextCursor;
    /** Page 2 declares has_next=true with next_cursor: "" (empty token must never be sent). */
    public boolean blankNextCursor;
    /** Page 2's next_cursor is a JSON number, not a string. */
    public boolean cursorAsNumber;
    /** Page 2 answers zero rows with has_next=true (the empty-page-with-next shape). */
    public boolean emptyPageWithNext;
    public boolean missingHasNext;
    public boolean hasNextAsString;
    public boolean itemsAsObject;
    public boolean itemAsString;
    public boolean rogueNextUrl;
    /** Raw token overriding the returned next cursor (e.g. "cur-1" for a repeat, or an unsafe one). */
    public String cursorOverride;
    /** Restricts the cursor override to the page at this number (0 = every page). */
    public int cursorOverrideOnPage;
    /** Pads 429/5xx error response bodies to exactly this many bytes (0 = plain "{}"). */
    public int errorBodyBytes;
    public long delayMs;
    /** Delays only the given page (0 = none); parks one request without stalling the eager first page. */
    public int delayOnPage;
    public long delayOnPageMs;
    /**
     * Event-controlled parking of one page (H03-CURSOR-TIMING-01 R2): while {@code gateOnPage}
     * matches, the server holds that page's response on {@code gate} until the test releases it —
     * the entered/release ordering replaces fixed sleeps and request-count polling for the
     * in-flight cancel/close counterexamples. The delay fields above stay for genuinely
     * elapsed-budget crossings.
     */
    public int gateOnPage;
    public PageGate gate;
  }

  private final MockWebServer server = new MockWebServer();
  private final Script script;
  private final List<String> paths = new CopyOnWriteArrayList<>();
  private final List<String> authorizations = new CopyOnWriteArrayList<>();
  private final Map<Integer, AtomicInteger> rateLimitHits = new ConcurrentHashMap<>();
  private final AtomicInteger failures = new AtomicInteger();
  private final AtomicInteger inFlight = new AtomicInteger();

  public MockCursorApi(Consumer<Script> configure) throws Exception {
    this.script = new Script();
    configure.accept(this.script);
    server.setDispatcher(dispatcher());
    server.start();
  }

  /** Base URL without a trailing resource path; connections append the registered resource path. */
  public String baseUrl() {
    return server.url("").toString();
  }

  public String urlPrefix() {
    return server.url("/players").toString();
  }

  public List<String> paths() {
    return List.copyOf(paths);
  }

  /** Authorization header of every received request, in order; proves credentials travel per page. */
  public List<String> authorizations() {
    return List.copyOf(authorizations);
  }

  /** Number of received requests whose query string is exactly the given cursor parameter. */
  public int requestsForCursor(String cursor) {
    String marker = "cursor=" + cursor + "&";
    String terminal = "cursor=" + cursor;
    return (int) paths.stream()
        .filter(path -> path.contains(marker) || path.endsWith(terminal))
        .count();
  }

  /**
   * Waits until every received request has been answered — a page parked by a scripted delay
   * included — so {@link #close()} never races a dispatcher thread that is still sleeping out
   * its late response.
   */
  public void awaitQuiesce(long timeoutMs) throws InterruptedException {
    long deadline = System.currentTimeMillis() + timeoutMs;
    while (inFlight.get() > 0) {
      if (System.currentTimeMillis() > deadline) throw new AssertionError("等待测试 API 空闲超时");
      Thread.sleep(10);
    }
    Thread.sleep(100); // let the parked response finish being written to the cancelled client
  }

  @Override
  public void close() throws Exception {
    server.shutdown();
  }

  private Dispatcher dispatcher() {
    return new Dispatcher() {
      @Override
      public MockResponse dispatch(RecordedRequest request) throws InterruptedException {
        inFlight.incrementAndGet();
        try {
          return answer(request);
        } finally {
          inFlight.decrementAndGet();
        }
      }
    };
  }

  private MockResponse answer(RecordedRequest request) throws InterruptedException {
    // Record before any scripted delay or gate: cross-thread cancel tests must observe the
    // in-flight page request while the server is still parking it.
    paths.add(request.getPath());
    authorizations.add(request.getHeader("Authorization"));
    // null = the first, cursor-less request; a cursor value identifies the page it fetches.
    String cursor = queryParam(request.getPath(), "cursor");
    int page = pageOf(cursor);
    if (script.gateOnPage > 0 && script.gateOnPage == page && script.gate != null)
      script.gate.park("server-page-" + page); // held until the test's entered/release ordering
    long delay = script.delayMs;
    if (script.delayOnPage > 0 && script.delayOnPage == page) delay = script.delayOnPageMs;
    if (delay > 0) Thread.sleep(delay);
    if (script.requiredAuthorization != null
        && !script.requiredAuthorization.equals(request.getHeader("Authorization")))
      return json(401, "{}");
    if (script.rateLimitOnPage == page && script.rateLimitOnPage > 0) {
      int hits = rateLimitHits.computeIfAbsent(page, key -> new AtomicInteger()).incrementAndGet();
      if (hits <= script.rateLimitTimes) {
        MockResponse limited = json(429, errorBody());
        if (script.retryAfter != null) limited.addHeader("Retry-After", script.retryAfter);
        return limited;
      }
    }
    if (script.failOnPage == page && script.failOnPage > 0 && failures.incrementAndGet() <= script.failTimes)
      return json(script.failStatus, errorBody());
    return json(200, pageBody(page));
  }

  /** The 1-based page number a request with the given cursor (null = first page) fetches. */
  private static int pageOf(String cursor) {
    if (cursor == null) return 1;
    // compliant tokens are cur-N; an unknown token still maps deterministically by suffix
    if (cursor.startsWith("cur-")) {
      try {
        return Integer.parseInt(cursor.substring(4)) + 1;
      } catch (NumberFormatException ignored) {
        return 2;
      }
    }
    return 2;
  }

  /**
   * Serves the page with the given number: rows {@code [(page-1)*size, page*size)}, the next
   * token {@code cur-page} while more pages remain, and {@code has_next=false} on the last page.
   * Scripted anomalies override individual fields exactly as documented per flag.
   */
  private String pageBody(int page) {
    boolean finalPage = page * script.pageSize >= script.totalRows;
    String items;
    if (script.itemsAsObject) {
      items = "{\"unexpected\":true}";
    } else {
      StringBuilder rows = new StringBuilder("[");
      int from = (page - 1) * script.pageSize;
      int count = 0;
      if (!(script.emptyPageWithNext && page == 2)) {
        for (int index = 0; index < script.pageSize && from + index < script.totalRows; index++) {
          if (index > 0) rows.append(',');
          int id = from + index + 1;
          if (script.itemAsString) rows.append('"').append(id).append('"');
          else rows.append("{\"id\":").append(id).append(",\"name\":\"player-").append(id).append("\"}");
          count++;
        }
      }
      rows.append(']');
      items = rows.toString();
      if (count == 0 && !finalPage) items = "[]"; // an empty non-final page for the with-next shape
    }
    StringBuilder data = new StringBuilder("{");
    data.append("\"items\":").append(items);
    if (script.rogueNextUrl) data.append(",\"next\":\"http://127.0.0.1:1/steal\"");
    boolean hasNext = (script.emptyPageWithNext && page == 2) || !finalPage;
    if (!script.missingHasNext)
      data.append(",\"has_next\":").append(script.hasNextAsString ? "\"yes\"" : hasNext);
    if (!script.missingNextCursor && !(script.blankNextCursor && page == 2)) {
      String token;
      if (script.stuckCursor && page >= 2) token = "cur-" + (page - 1); // echoes what page N consumed
      else if (script.duplicateCursor && page >= 3) token = "cur-1"; // a token page 1 already returned
      else if (finalPage) token = null;
      else token = "cur-" + page;
      if (script.cursorOverride != null
          && (script.cursorOverrideOnPage == 0 || script.cursorOverrideOnPage == page))
        token = script.cursorOverride;
      if (token != null) {
        data.append(",\"next_cursor\":");
        if (script.cursorAsNumber && page == 2) data.append(token);
        else data.append('"').append(token).append('"');
      }
    } else if (script.blankNextCursor && page == 2) {
      data.append(",\"next_cursor\":\"\"");
    }
    data.append("}");
    return "{\"data\":" + data + "}";
  }

  /** Error body of an exact byte size ({@code {"e":"xxx…"}}); error bodies count toward budgets too. */
  private String errorBody() {
    return script.errorBodyBytes <= 0 ? "{}" : "{\"e\":\"" + "x".repeat(script.errorBodyBytes - 8) + "\"}";
  }

  private static String queryParam(String path, String name) {
    int query = path.indexOf('?');
    if (query < 0) return null;
    for (String pair : path.substring(query + 1).split("&")) {
      int eq = pair.indexOf('=');
      if (eq > 0 && pair.substring(0, eq).equals(name)) return pair.substring(eq + 1);
    }
    return null;
  }

  private static MockResponse json(int status, String body) {
    return new MockResponse()
        .setResponseCode(status)
        .setBody(body)
        .addHeader("Content-Type", "application/json");
  }
}
