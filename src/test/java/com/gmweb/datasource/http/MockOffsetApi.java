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
 * Isolated local offset/limit test API backing the offset pagination tests; no real endpoint
 * involved (H03-HTTP-OFFSET-DESIGN-D05 §11). The default compliant mode answers a request
 * {@code (offset o, limit L)} by skipping {@code o} positions, returning {@code min(L, |S|-o)}
 * rows and {@code hasNext = o+L < |S|} — each window supplies exactly the design's target set
 * T(n), so apart from an empty source it never produces an empty window with {@code hasNext=false}.
 *
 * <p>Each window answers {@code {"data":{"items":[...],"has_next":B,"offset":o}}} with scripted
 * anomalies (rate limits, server errors, duplicate windows, rogue next URLs, raw-JSON echo
 * overrides). Restriction scripts model the documented integrity limits, never failures:
 * {@code skipRows} (the V01 skipping vendor — layer 3, truly undetectable), {@code shortWindow}
 * (a non-final underfilled window with {@code hasNext=true} — layer 2, observable but not
 * escalated) and {@code finalEmptyWindow} (a forced {@code items=[]} + {@code hasNext=false}
 * shape — the R4 response-shape test). Request paths are recorded so tests can prove the
 * adapter never follows server-provided URLs and always advances by the registered limit.
 */
public final class MockOffsetApi implements AutoCloseable {
  public static final class Script {
    // Fields are public so cross-package test classes (e.g. the export job tests) can script windows.
    public int totalRows = 425;
    public int limit = 100;
    public String requiredAuthorization;
    /** Offsets are zero-based, so every offset script uses -1 as its "off" sentinel. */
    public int failOnOffset = -1;
    public int failStatus = 500;
    public int failTimes = Integer.MAX_VALUE;
    public int rateLimitOnOffset = -1;
    public int rateLimitTimes;
    public String retryAfter;
    public boolean emptyPageWithNext;
    public boolean duplicatePage;
    public boolean staleEcho;
    public boolean missingHasNext;
    public boolean hasNextAsString;
    public boolean itemsAsObject;
    public boolean itemAsString;
    public boolean rogueNextUrl;
    /** Raw JSON token overriding the offset echo (e.g. "0.5", "4294967297", "\"100\"", "1e2"). */
    public String echoOverride;
    /** Restricts the echo override to the window at this offset (-1 = every window). */
    public int echoOverrideOnOffset = -1;
    /** Omits the offset echo field entirely (rejected when offsetEchoField is registered). */
    public boolean omitEcho;
    /** Returns limit+1 rows on the second window (the over-limit counterexample R19). */
    public boolean oversizeWindow;
    /** Pads 429/5xx error response bodies to exactly this many bytes (0 = plain "{}"). */
    public int errorBodyBytes;
    public long delayMs;
    /** Delays only the given window's request (-1 = none); parks one request without stalling the eager first window. */
    public int delayOnOffset = -1;
    public long delayOnOffsetMs;
    /** Layer-3 restriction script: at most 50 rows per window, skipping the offset positions. */
    public boolean skipRows;
    /** Layer-2 observable short-window signal: the second window returns 30 rows with hasNext=true. */
    public boolean shortWindow;
    /** R4 shape script: the final window answers items=[] with hasNext=false. */
    public boolean finalEmptyWindow;
  }

  private static final int SKIP_ROWS_PER_WINDOW = 50;
  private static final int SHORT_WINDOW_ROWS = 30;

  private final MockWebServer server = new MockWebServer();
  private final Script script;
  private final List<String> paths = new CopyOnWriteArrayList<>();
  private final List<String> authorizations = new CopyOnWriteArrayList<>();
  private final Map<Integer, AtomicInteger> rateLimitHits = new ConcurrentHashMap<>();
  private final AtomicInteger failures = new AtomicInteger();
  private final AtomicInteger inFlight = new AtomicInteger();

  public MockOffsetApi(Consumer<Script> configure) throws Exception {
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

  /** Authorization header of every received request, in order; proves credentials travel per window. */
  public List<String> authorizations() {
    return List.copyOf(authorizations);
  }

  public int requestsForOffset(long offset) {
    String marker = "offset=" + offset + "&";
    return (int) paths.stream().filter(path -> path.contains(marker)).count();
  }

  /**
   * Waits until every received request has been answered — a window parked by a scripted delay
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
    // Record before any scripted delay: cross-thread cancel tests must observe the in-flight
    // window request while the server is still parking it.
    paths.add(request.getPath());
    authorizations.add(request.getHeader("Authorization"));
    // null = param-less request (e.g. the connection metadata fetch): it is never a window, so
    // no offset-scripted failure/rate-limit/delay may ever match it (all use -1 sentinels).
    Integer offset = queryParam(request.getPath(), "offset");
    long delay = script.delayMs;
    if (offset != null && script.delayOnOffset >= 0 && script.delayOnOffset == offset)
      delay = script.delayOnOffsetMs;
    if (delay > 0) Thread.sleep(delay);
    if (script.requiredAuthorization != null
        && !script.requiredAuthorization.equals(request.getHeader("Authorization")))
      return json(401, "{}");
    if (offset != null && script.rateLimitOnOffset == offset) {
      int hits = rateLimitHits.computeIfAbsent(offset, key -> new AtomicInteger()).incrementAndGet();
      if (hits <= script.rateLimitTimes) {
        MockResponse limited = json(429, errorBody());
        if (script.retryAfter != null) limited.addHeader("Retry-After", script.retryAfter);
        return limited;
      }
    }
    if (offset != null && script.failOnOffset == offset && failures.incrementAndGet() <= script.failTimes)
      return json(script.failStatus, errorBody());
    Integer requestedLimit = queryParam(request.getPath(), "limit");
    int limit = requestedLimit != null && requestedLimit > 0 ? requestedLimit : script.limit;
    return json(200, windowBody(offset == null ? 0 : offset, limit));
  }

  /**
   * Serves the window at the given offset. The compliant mode supplies exactly the design's
   * target set T(n); the restriction scripts deliberately deviate (documented limits, not
   * failures); the shape scripts force otherwise-unreachable response shapes.
   */
  private String windowBody(int offset, int limit) {
    boolean finalWindow = offset + limit >= script.totalRows;
    boolean emptyWithNext = script.emptyPageWithNext && offset == script.limit;
    String items;
    if (script.itemsAsObject) {
      items = "{\"unexpected\":true}";
    } else {
      int from = script.duplicatePage && offset >= script.limit ? 0 : offset;
      int count = Math.min(limit, Math.max(0, script.totalRows - from));
      if (script.skipRows) count = Math.min(SKIP_ROWS_PER_WINDOW, Math.max(0, script.totalRows - from));
      if (script.shortWindow && offset == script.limit) count = SHORT_WINDOW_ROWS;
      if (script.oversizeWindow && offset == script.limit) count = limit + 1;
      if (script.finalEmptyWindow && finalWindow) count = 0;
      if (emptyWithNext) count = 0;
      StringBuilder rows = new StringBuilder("[");
      for (int index = 0; index < count; index++) {
        if (index > 0) rows.append(',');
        int id = from + index + 1;
        if (script.itemAsString) rows.append('"').append(id).append('"');
        else rows.append("{\"id\":").append(id).append(",\"name\":\"player-").append(id).append("\"}");
      }
      rows.append(']');
      items = rows.toString();
    }
    StringBuilder data = new StringBuilder("{");
    data.append("\"items\":").append(items);
    if (script.rogueNextUrl) data.append(",\"next\":\"http://127.0.0.1:1/steal\"");
    if (!script.missingHasNext) {
      boolean hasNext = emptyWithNext || !finalWindow;
      data.append(",\"has_next\":").append(script.hasNextAsString ? "\"yes\"" : hasNext);
    }
    if (!script.omitEcho) {
      String echo = script.staleEcho ? "0" : String.valueOf(offset);
      if (script.echoOverride != null
          && (script.echoOverrideOnOffset < 0 || script.echoOverrideOnOffset == offset))
        echo = script.echoOverride;
      data.append(",\"offset\":").append(echo);
    }
    data.append("}");
    return "{\"data\":" + data + "}";
  }

  /** Error body of an exact byte size ({@code {"e":"xxx…"}}); error bodies count toward budgets too. */
  private String errorBody() {
    return script.errorBodyBytes <= 0 ? "{}" : "{\"e\":\"" + "x".repeat(script.errorBodyBytes - 8) + "\"}";
  }

  private static Integer queryParam(String path, String name) {
    int query = path.indexOf('?');
    if (query < 0) return null;
    for (String pair : path.substring(query + 1).split("&")) {
      int eq = pair.indexOf('=');
      if (eq > 0 && pair.substring(0, eq).equals(name)) return Integer.parseInt(pair.substring(eq + 1));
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
