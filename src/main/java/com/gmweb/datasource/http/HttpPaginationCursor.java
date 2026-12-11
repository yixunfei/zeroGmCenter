package com.gmweb.datasource.http;

import com.gmweb.datasource.DataContract.*;
import com.gmweb.datasource.PaginationBudgetFailure;
import com.gmweb.datasource.QueryCursor;
import com.gmweb.remote.RemoteHttpClient;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Physical page/pageSize pagination reader for one registered HTTP endpoint.
 *
 * <p>Protocol (only the registered {@link HttpPagination} parameters are used; nothing is
 * discovered from responses): request {@code GET {urlPrefix}?{pageParam}={page}&{pageSizeParam}={size}}
 * with pages starting at 1. The response carries the items array at {@code itemsField}, an
 * explicit boolean end marker at {@code hasNextField} and optionally a page echo at
 * {@code pageEchoField} that must equal the requested page. Only {@code hasNext=false} confirms
 * completion; a short page never implies completion. Requests are never built from URLs returned
 * by the server.
 *
 * <p>Transport concerns — retries with the per-request policy review, the request/byte budgets,
 * the shared wall-clock deadline, cancellable subscription establishment and the commit/close
 * synchronization — live once in the shared {@link HttpPaginationTransport} and are used verbatim
 * by the offset cursor too; this class owns only the page arithmetic, the page response parsing
 * and the end proof. Every response is parsed and converted entirely into local variables and an
 * immutable {@link HttpPendingCommit}; the only writes of the five protocol state classes
 * ({@code rowsRead}, {@code buffer}, {@code seenPages}, {@code fields}, {@code endConfirmed})
 * happen inside the transport's {@code admitCommit} gate, so a closed, expired or over-budget
 * page leaves zero new state behind.
 *
 * <p>Page-echo rule (H03-EXPORT-ECHO-01): when {@code pageEchoField} is registered, the echo must
 * be a JSON number whose exact mathematical value equals the requested integer page, compared
 * losslessly via the shared {@link HttpPaginationTransport#integralEchoMatches} — integral
 * decimal or scientific forms ({@code 1.0}, {@code 1e0}) are legal, fractional values,
 * out-of-range integers, huge magnitudes and non-numbers are rejected, and no rounding ever maps
 * a non-equal value onto the page.
 */
final class HttpPaginationCursor implements QueryCursor {
  private final String namespace;
  private final HttpPagination protocol;
  private final HttpPaginationTransport transport;
  private final HttpCursorCommitter commit;
  private int nextPage = 1;

  HttpPaginationCursor(
      RemoteHttpClient http,
      String urlPrefix,
      Map<String, String> headers,
      String namespace,
      HttpPagination protocol,
      Duration pageTimeout,
      Runnable guard) {
    this.namespace = namespace;
    this.protocol = protocol;
    this.transport =
        new HttpPaginationTransport(
            http, urlPrefix, headers, pageTimeout, guard,
            protocol.maxRequests(), protocol.maxBytes(), protocol.maxDurationMs());
    this.commit = transport.newCommitter(protocol.maxRows());
    fetchPage(); // first page is read eagerly, matching the other connectors' cursor behavior
  }

  @Override
  public List<Field> fields() {
    List<Field> inferred = commit.fieldsOrNull();
    return inferred == null ? List.of() : inferred;
  }

  @Override
  public String consistency() {
    return "HTTP 逐页分页读取；不提供跨页快照，完整以协议结束标记确认为准";
  }

  @Override
  public synchronized Map<String, Object> next() {
    transport.requireActive();
    if (commit.bufferedRows().isEmpty()) {
      if (commit.hasEnded()) return null;
      fetchPage();
    }
    return commit.bufferedRows().poll();
  }

  /** Delegates to the transport's fixed-order close; see {@link HttpPaginationTransport#close}. */
  @Override
  public void close() {
    transport.close(commit);
  }

  /**
   * Test observation access to this cursor's committer for the R41–R44 latch assertions
   * (H03-HTTP-OFFSET-DESIGN-D05 §11.8); package-private on purpose and never called by any
   * production path.
   */
  HttpCursorCommitter committer() {
    return commit;
  }

  /**
   * Only the explicit {@code hasNext=false} end marker confirms a complete read; a cursor closed
   * early, cancelled or aborted on a protocol or budget failure reports an unconfirmed end. The
   * caller drives {@link #next()} to its null in the same thread, so a plain read of the flag
   * established by that call is sufficient (the export layer consults this before publishing).
   */
  @Override
  public boolean confirmsCompleteRead() {
    return commit.hasEnded();
  }

  /**
   * A further row costs a new page request only when the local buffer is drained and the protocol
   * end marker has not confirmed completion; a confirmed end or a buffered row answers locally.
   */
  @Override
  public synchronized boolean probeNeedsNewPageRequest() {
    return !commit.hasEnded() && commit.bufferedRows().isEmpty();
  }

  private void fetchPage() {
    if (commit.rowsRead() >= commit.maxRows())
      throw new PaginationBudgetFailure("已达总行数预算，连续读取终止；可调整登记预算或缩小范围后重试");
    int page = nextPage;
    nextPage++;
    String url =
        transport.urlFor(
            protocol.pageParam() + "=" + page + "&" + protocol.pageSizeParam() + "=" + protocol.pageSize());
    RemoteHttpClient.ControlledGet response = transport.fetch(url);
    transport.checkDeadline(); // a response received inside the budget can still cross the line before processing
    absorb(page, response.body());
  }

  /**
   * Parses and validates one page response into a fully local candidate and commits it through
   * the transport's gate. Shape violations (non-JSON, non-object root, missing array field, an
   * oversized page, a missing or non-boolean end marker, an empty page with next, non-object
   * items, a mismatched echo) throw before any state is touched; the row budget and the duplicate
   * fingerprint are re-checked authoritatively inside the gate.
   */
  private void absorb(int page, byte[] body) {
    Object scoped = HttpResponses.applyNamespace(HttpPaginationTransport.parseJson(body), namespace);
    if (!(scoped instanceof Map<?, ?>)) throw new IllegalArgumentException("API 响应不是 JSON 对象，无法解析分页协议");
    Object items = HttpResponses.resolve(scoped, protocol.itemsField());
    if (!(items instanceof List<?> list)) throw new IllegalArgumentException("分页数据字段不是数组，请核对登记的响应字段路径");
    if (list.size() > protocol.pageSize())
      throw new IllegalArgumentException("单页返回 " + list.size() + " 行，超过登记页大小 " + protocol.pageSize());
    Object marker = HttpResponses.resolve(scoped, protocol.hasNextField());
    if (!(marker instanceof Boolean hasNext))
      throw new IllegalArgumentException("分页结束标记缺失或不是布尔值，无法确认结束状态");
    if (protocol.pageEchoField() != null) requireExactPageEcho(body, page);
    if (list.isEmpty() && hasNext)
      throw new IllegalArgumentException("服务端返回空页但声明还有下一页，分页协议不一致");
    List<Map<String, Object>> rows = convertRows(list);
    HttpPendingCommit pending =
        new HttpPendingCommit(
            rows.size(),
            HttpPaginationTransport.fingerprint(list),
            HttpResponses.describe(rows),
            rows,
            !hasNext);
    transport.admitCommit(commit, pending);
  }

  /** Converts the raw JSON array into plain rows; every element must be a JSON object. */
  private static List<Map<String, Object>> convertRows(List<?> list) {
    List<Map<String, Object>> rows = new ArrayList<>();
    for (Object item : list) {
      if (!(item instanceof Map<?, ?>)) throw new IllegalArgumentException("API 数组必须由数据对象组成");
      Map<String, Object> row = new LinkedHashMap<>();
      ((Map<?, ?>) item).forEach((key, value) -> row.put(String.valueOf(key), value));
      rows.add(row);
    }
    return rows;
  }

  /**
   * Exact page-echo verification (H03-EXPORT-ECHO-01). The echo is re-read from the raw response
   * body with exact numeric parsing and compared losslessly; only a number whose exact
   * mathematical value equals the requested integer page is accepted, so a wrong page can never
   * earn an end confirmation. NaN and infinite literals are not valid JSON and are rejected by
   * the parser itself; an unregistered echo field never reaches this method.
   */
  private void requireExactPageEcho(byte[] body, int page) {
    Object echo =
        HttpResponses.resolve(
            HttpResponses.applyNamespace(HttpPaginationTransport.parseExactJson(body), namespace),
            protocol.pageEchoField());
    if (!pageEchoMatches(echo, page))
      throw new IllegalArgumentException("服务端页标与请求页标不一致（分页未前进或返回错页）");
  }

  /**
   * Lossless page-echo equality (H03-EXPORT-ECHO-01); delegates to the shared integral matcher
   * used by both pagination modes.
   */
  static boolean pageEchoMatches(Object echo, int page) {
    return HttpPaginationTransport.integralEchoMatches(echo, page);
  }

  /** Kept as the historical static seam; the implementation lives in the shared transport. */
  static long retryAfterMs(String header) {
    return HttpPaginationTransport.retryAfterMs(header);
  }
}
