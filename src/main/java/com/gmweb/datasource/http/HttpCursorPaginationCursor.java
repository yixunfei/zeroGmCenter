package com.gmweb.datasource.http;

import com.gmweb.datasource.DataContract.*;
import com.gmweb.datasource.PaginationBudgetFailure;
import com.gmweb.datasource.QueryCursor;
import com.gmweb.remote.RemoteHttpClient;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Physical cursor-pagination reader for one registered HTTP endpoint
 * (H03-HTTP-CURSOR-IMPLEMENTATION R1).
 *
 * <p>Protocol (only the registered {@link HttpCursorPagination} parameters are used; nothing is
 * discovered from responses): the first request is {@code GET {urlPrefix}} (the registered
 * {@code pageSize} is sent via the registered page-size parameter only when the registration
 * names one — this contract keeps the page size client-side, bounding the accepted array), and
 * every later request is {@code GET {urlPrefix}?{cursorParam}={cursor}} with the opaque token the
 * previous response returned at {@code nextCursorField}. The token is validated against a safe
 * character set and percent-encoded — it is never parsed, never written into the path or any
 * other query parameter, and URLs returned by the server are never requested. Every response must
 * carry the items array at {@code itemsField} and the boolean end marker at {@code hasNextField};
 * a response with {@code hasNext=true} must additionally carry a present, non-blank, structurally
 * valid next cursor — an empty cursor is never sent back to the server. Only {@code hasNext=false}
 * confirms completion; a short page never implies completion.
 *
 * <p>Non-advancement detection: every accepted cursor is remembered in {@code seenCursors}; the
 * next request's cursor must never repeat one already used, and the token a page returns must
 * differ from the token that page consumed (a self-referencing loop is a stuck pagination). A
 * duplicate or stuck cursor fails before any request leaves or any state is written.
 *
 * <p>Like the page and offset cursors, this class owns only the cursor arithmetic, the response
 * parsing and the end proof; retries, budgets, the shared deadline, cancellable subscriptions and
 * the commit/close synchronization are the one shared {@link HttpPaginationTransport}, and the
 * five protocol state classes live only in the {@link HttpCursorCommitter} written exclusively
 * inside {@code admitCommit}.
 */
final class HttpCursorPaginationCursor implements QueryCursor {
  private final String namespace;
  private final HttpCursorPagination protocol;
  private final HttpPaginationTransport transport;
  private final HttpCursorCommitter commit;
  /** Cursors already consumed by an accepted request; the loop guard of the whole read. */
  private final Set<String> seenCursors = new HashSet<>();
  /** The cursor the in-flight/last accepted request consumed; null only before the first page. */
  private String consumedCursor;
  /** The pending cursor the last absorbed page returned; null while no further page may leave. */
  private String nextCursor;

  HttpCursorPaginationCursor(
      RemoteHttpClient http,
      String urlPrefix,
      Map<String, String> headers,
      String namespace,
      HttpCursorPagination protocol,
      Duration pageTimeout,
      Runnable guard) {
    this.namespace = namespace;
    this.protocol = protocol;
    this.transport =
        new HttpPaginationTransport(
            http, urlPrefix, headers, pageTimeout, guard,
            protocol.maxRequests(), protocol.maxBytes(), protocol.maxDurationMs());
    this.commit = transport.newCommitter(protocol.maxRows());
    fetchPage(null); // first page is read eagerly without a cursor parameter, matching the others
  }

  @Override
  public List<Field> fields() {
    List<Field> inferred = commit.fieldsOrNull();
    return inferred == null ? List.of() : inferred;
  }

  @Override
  public String consistency() {
    return "HTTP 逐页游标分页读取；不提供跨页快照，完整以协议结束标记确认为准";
  }

  @Override
  public synchronized Map<String, Object> next() {
    transport.requireActive();
    if (commit.bufferedRows().isEmpty()) {
      if (commit.hasEnded()) return null;
      fetchPage(nextCursor);
    }
    return commit.bufferedRows().poll();
  }

  /** Delegates to the transport's fixed-order close; see {@link HttpPaginationTransport#close}. */
  @Override
  public void close() {
    transport.close(commit);
  }

  /**
   * Test observation access to this cursor's committer for latch assertions, mirroring the page
   * and offset cursors; package-private on purpose and never called by any production path.
   */
  HttpCursorCommitter committer() {
    return commit;
  }

  /** Only the explicit {@code hasNext=false} end marker confirms a complete read. */
  @Override
  public boolean confirmsCompleteRead() {
    return commit.hasEnded();
  }

  /** Same lookahead semantics as the page and offset cursors: a drained, unended buffer pages. */
  @Override
  public synchronized boolean probeNeedsNewPageRequest() {
    return !commit.hasEnded() && commit.bufferedRows().isEmpty();
  }

  /**
   * Fetches one page with the given cursor token (null for the first page). The token must be
   * structurally valid, must never repeat an already consumed cursor, and is percent-encoded into
   * the one registered query parameter; a duplicate or stuck cursor fails before any request
   * leaves. A page whose rows exhaust the row budget fails before the next request is prepared.
   */
  private void fetchPage(String cursor) {
    if (commit.rowsRead() >= commit.maxRows())
      throw new PaginationBudgetFailure("已达总行数预算，连续读取终止；可调整登记预算或缩小范围后重试");
    String url = urlFor(cursor);
    RemoteHttpClient.ControlledGet response = transport.fetch(url);
    transport.checkDeadline(); // a response received inside the budget can still cross the line
    absorb(cursor, response.body());
  }

  /** Builds the request URL: the registered prefix plus, from page two on, the encoded cursor. */
  private String urlFor(String cursor) {
    String size = protocol.pageSizeParam() == null ? "" : pageSizeQuery();
    if (cursor == null) return transport.urlFor(size);
    protocol.requireValidCursor(cursor);
    String encoded = URLEncoder.encode(cursor, StandardCharsets.UTF_8);
    String query = protocol.cursorParam() + "=" + encoded;
    return transport.urlFor(size.isEmpty() ? query : size + "&" + query);
  }

  /**
   * The registered page-size parameter travels on every request when the registration names one,
   * so the server can honour the same bound the adapter enforces on the accepted array.
   */
  private String pageSizeQuery() {
    return protocol.pageSizeParam() + "=" + protocol.pageSize();
  }

  /**
   * Parses and validates one page response into a fully local candidate and commits it through
   * the transport's gate. Shape violations (non-JSON, non-object root, a missing array field, an
   * oversized page, a missing or non-boolean end marker, non-object items, an empty page with
   * next, a missing/blank/structurally invalid cursor while next is declared, a cursor repeating
   * an already consumed one, a cursor equal to the one this page consumed) throw before any state
   * is touched; the row budget and the duplicate fingerprint are re-checked inside the gate.
   */
  private void absorb(String consumed, byte[] body) {
    Object scoped = HttpResponses.applyNamespace(HttpPaginationTransport.parseJson(body), namespace);
    if (!(scoped instanceof Map<?, ?>)) throw new IllegalArgumentException("API 响应不是 JSON 对象，无法解析分页协议");
    Object items = HttpResponses.resolve(scoped, protocol.itemsField());
    if (!(items instanceof List<?> list)) throw new IllegalArgumentException("分页数据字段不是数组，请核对登记的响应字段路径");
    if (list.size() > protocol.pageSize())
      throw new IllegalArgumentException("单页返回 " + list.size() + " 行，超过登记页大小 " + protocol.pageSize());
    Object marker = HttpResponses.resolve(scoped, protocol.hasNextField());
    if (!(marker instanceof Boolean hasNext))
      throw new IllegalArgumentException("分页结束标记缺失或不是布尔值，无法确认结束状态");
    String cursor = nextCursorToken(scoped);
    if (hasNext) protocol.requireValidCursor(cursor);
    else if (cursor != null && !cursor.isBlank()) protocol.requireValidCursor(cursor);
    if (list.isEmpty() && hasNext)
      throw new IllegalArgumentException("服务端返回空页但声明还有下一页，分页协议不一致");
    if (hasNext) {
      if (consumed != null && cursor.equals(consumed))
        throw new IllegalArgumentException("服务端返回的游标与本次请求相同，分页未前进");
      if (!seenCursors.add(cursor))
        throw new IllegalArgumentException("检测到重复游标，分页未前进");
      this.nextCursor = cursor;
    } else {
      this.nextCursor = null;
    }
    if (consumed != null) markConsumed(consumed);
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

  /**
   * Extracts the raw next-cursor token: null when the field is absent entirely, the string value
   * when it is a JSON string (any other JSON type is structurally invalid and fails inside
   * {@code requireValidCursor}).
   */
  private String nextCursorToken(Object scoped) {
    Object token = HttpResponses.resolve(scoped, protocol.nextCursorField());
    return token instanceof String value ? value : token == null ? null : "";
  }

  /** Records the cursor an accepted request consumed; the first page has no token to record. */
  private void markConsumed(String consumed) {
    seenCursors.add(consumed);
    this.consumedCursor = consumed;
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
}
