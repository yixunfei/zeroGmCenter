package com.gmweb.datasource.http;

import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import okhttp3.mockwebserver.Dispatcher;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;

/**
 * Isolated local page/pageSize test API backing the pagination tests; no real endpoint involved.
 * Each page answers {@code {"data":{"items":[...],"has_next":B,"page":N}}} with scripted
 * anomalies (rate limits, server errors, duplicate pages, stale echoes, rogue next URLs).
 * Request paths are recorded so tests can prove the adapter never follows server-provided URLs.
 */
public final class MockPageApi implements AutoCloseable {
  public static final class Script {
    // Fields are public so cross-package test classes (e.g. the export job tests) can script pages.
    public int totalRows = 425;
    public int pageSize = 100;
    public String requiredAuthorization;
    public int failOnPage;
    public int failStatus = 500;
    public int failTimes = Integer.MAX_VALUE;
    public int rateLimitOnPage;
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
    /** Raw JSON token overriding the page echo (e.g. "1.5", "4294967297", "\"1\"", "1e0"). */
    public String echoOverride;
    /** Omits the page echo field entirely (rejected when pageEchoField is registered). */
    public boolean omitEcho;
    /** Pads 429/5xx error response bodies to exactly this many bytes (0 = plain "{}"). */
    public int errorBodyBytes;
    public long delayMs;
    /** Delays only the given page (0 = none); lets tests park one page request without stalling the eager first page. */
    public int delayOnPage;
    public long delayOnPageMs;
    /** Optional release gate for a delayed response so close tests can end it deterministically. */
    public CountDownLatch delayRelease;
  }

  private final MockWebServer server = new MockWebServer();
  private final Script script;
  private final List<String> paths = new CopyOnWriteArrayList<>();
  private final List<String> authorizations = new CopyOnWriteArrayList<>();
  private final Map<Integer, AtomicInteger> rateLimitHits = new ConcurrentHashMap<>();
  private final AtomicInteger failures = new AtomicInteger();
  private final AtomicInteger inFlight = new AtomicInteger();

  public MockPageApi(Consumer<Script> configure) throws Exception {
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

  public int requestsForPage(int page) {
    String marker = "page=" + page + "&";
    return (int) paths.stream().filter(path -> path.contains(marker)).count();
  }

  /** Waits until every received request has completed before the server is shut down. */
  public void awaitQuiesce(long timeoutMs) throws InterruptedException {
    long deadline = System.currentTimeMillis() + timeoutMs;
    while (inFlight.get() > 0) {
      if (System.currentTimeMillis() > deadline) throw new AssertionError("等待测试 API 空闲超时");
      Thread.sleep(10);
    }
    Thread.sleep(100);
  }

  /** Releases any response deliberately parked by a close/cancellation test. */
  public void releaseDelayedResponses() {
    if (script.delayRelease != null) script.delayRelease.countDown();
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
    // page request while the server is still parking it.
    paths.add(request.getPath());
    authorizations.add(request.getHeader("Authorization"));
    long delay = script.delayMs;
    if (script.delayOnPage > 0 && script.delayOnPage == queryParam(request.getPath(), "page"))
      delay = script.delayOnPageMs;
    if (delay > 0) {
      if (script.delayRelease != null) script.delayRelease.await(delay, TimeUnit.MILLISECONDS);
      else Thread.sleep(delay);
    }
    if (script.requiredAuthorization != null
        && !script.requiredAuthorization.equals(request.getHeader("Authorization")))
      return json(401, "{}");
    int page = queryParam(request.getPath(), "page");
    if (script.rateLimitOnPage == page) {
      int hits = rateLimitHits.computeIfAbsent(page, key -> new AtomicInteger()).incrementAndGet();
      if (hits <= script.rateLimitTimes) {
        MockResponse limited = json(429, errorBody());
        if (script.retryAfter != null) limited.addHeader("Retry-After", script.retryAfter);
        return limited;
      }
    }
    if (script.failOnPage == page && failures.incrementAndGet() <= script.failTimes)
      return json(script.failStatus, errorBody());
    int requestedSize = queryParam(request.getPath(), "page_size");
    if (requestedSize <= 0) requestedSize = script.pageSize; // single-response/full-shape requests
    return json(200, pageBody(page, requestedSize));
  }

  /** Serves {@code size} rows for the page, honoring the requested page_size like a real API. */
  private String pageBody(int page, int size) {
    boolean emptyWithNext = script.emptyPageWithNext && page == 2;
    String items;
    if (script.itemsAsObject) {
      items = "{\"unexpected\":true}";
    } else {
      StringBuilder rows = new StringBuilder("[");
      boolean empty = emptyWithNext;
      if (!empty) {
        int sourcePage = script.duplicatePage && page >= 2 ? 1 : page;
        int from = (sourcePage - 1) * size;
        for (int index = 0; index < size && from + index < script.totalRows; index++) {
          if (index > 0) rows.append(',');
          int id = from + index + 1;
          if (script.itemAsString) rows.append('"').append(id).append('"');
          else rows.append("{\"id\":").append(id).append(",\"name\":\"player-").append(id).append("\"}");
        }
      }
      rows.append(']');
      items = rows.toString();
    }
    StringBuilder data = new StringBuilder("{");
    data.append("\"items\":").append(items);
    if (script.rogueNextUrl) data.append(",\"next\":\"http://127.0.0.1:1/steal\"");
    if (!script.missingHasNext) {
      boolean hasNext = emptyWithNext || (page * size) < script.totalRows;
      data.append(",\"has_next\":").append(script.hasNextAsString ? "\"yes\"" : hasNext);
    }
    if (!script.omitEcho) {
      data.append(",\"page\":").append(script.echoOverride != null ? script.echoOverride : (script.staleEcho ? 1 : page));
    }
    data.append("}");
    return "{\"data\":" + data + "}";
  }

  /** Error body of an exact byte size ({@code {"e":"xxx…"}}); error bodies count toward budgets too. */
  private String errorBody() {
    return script.errorBodyBytes <= 0 ? "{}" : "{\"e\":\"" + "x".repeat(script.errorBodyBytes - 8) + "\"}";
  }

  private static int queryParam(String path, String name) {
    int query = path.indexOf('?');
    if (query < 0) return -1;
    for (String pair : path.substring(query + 1).split("&")) {
      int eq = pair.indexOf('=');
      if (eq > 0 && pair.substring(0, eq).equals(name)) return Integer.parseInt(pair.substring(eq + 1));
    }
    return -1;
  }

  private static MockResponse json(int status, String body) {
    return new MockResponse()
        .setResponseCode(status)
        .setBody(body)
        .addHeader("Content-Type", "application/json");
  }
}
