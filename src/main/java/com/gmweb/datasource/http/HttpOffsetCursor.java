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
 * Physical offset/limit pagination reader for one registered HTTP endpoint
 * (H03-HTTP-OFFSET-DESIGN-D05 §3).
 *
 * <p>Protocol (only the registered {@link HttpOffsetPagination} parameters are used; nothing is
 * discovered from responses): request {@code GET {urlPrefix}?{offsetParam}={offset}&{limitParam}={limit}}
 * with the offset starting at 0. The offset advances by the registered {@code limit} regardless
 * of how many rows a window actually returned — a short window never re-scales the step and never
 * implies completion; only the explicit {@code hasNext=false} end marker confirms completion. An
 * empty window with {@code hasNext=false} is a legal terminal shape; an empty window with next,
 * a duplicate window, an oversized window, a non-boolean end marker and a mismatched offset echo
 * are all rejected. URLs returned by the server are never requested.
 *
 * <p>Like the page cursor, this class owns only the window arithmetic, the response parsing and
 * the end proof; retries, budgets, the shared deadline, cancellable subscriptions and the
 * commit/close synchronization are the one shared {@link HttpPaginationTransport}. Every response
 * is parsed into local variables and an immutable {@link HttpPendingCommit}, and the five
 * protocol state classes are written only inside {@code admitCommit}.
 *
 * <p>Offset-echo rule: when {@code offsetEchoField} is registered, the echo must be a JSON number
 * whose exact mathematical value equals the requested offset ({@code 0}, {@code 0.0}, {@code 0e0}
 * are all legal zeroes), compared losslessly via the shared integral matcher — fractional values,
 * high-precision neighbours, out-of-range integers and non-numbers are rejected.
 */
final class HttpOffsetCursor implements QueryCursor {
  /** Hard bound of the offset arithmetic: a window must never advance past 10^8 (D05 §4.2). */
  private static final long MAX_OFFSET = 100_000_000L;

  private final String namespace;
  private final HttpOffsetPagination protocol;
  private final HttpPaginationTransport transport;
  private final HttpCursorCommitter commit;
  private long nextOffset = 0;

  HttpOffsetCursor(
      RemoteHttpClient http,
      String urlPrefix,
      Map<String, String> headers,
      String namespace,
      HttpOffsetPagination protocol,
      Duration pageTimeout,
      Runnable guard) {
    this.namespace = namespace;
    this.protocol = protocol;
    this.transport =
        new HttpPaginationTransport(
            http, urlPrefix, headers, pageTimeout, guard,
            protocol.maxRequests(), protocol.maxBytes(), protocol.maxDurationMs());
    this.commit = transport.newCommitter(protocol.maxRows());
    fetchWindow(); // first window is read eagerly, matching the other connectors' cursor behavior
  }

  @Override
  public List<Field> fields() {
    List<Field> inferred = commit.fieldsOrNull();
    return inferred == null ? List.of() : inferred;
  }

  @Override
  public String consistency() {
    return "HTTP 逐窗 offset 分页读取；不提供跨页快照，完整以协议结束标记确认为准";
  }

  @Override
  public synchronized Map<String, Object> next() {
    transport.requireActive();
    if (commit.bufferedRows().isEmpty()) {
      if (commit.hasEnded()) return null;
      fetchWindow();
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

  /** Only the explicit {@code hasNext=false} end marker confirms a complete read (D05 §3.4). */
  @Override
  public boolean confirmsCompleteRead() {
    return commit.hasEnded();
  }

  /**
   * A further row costs a new window request only when the local buffer is drained and the
   * protocol end marker has not confirmed completion; a confirmed end or a buffered row answers
   * locally.
   */
  @Override
  public synchronized boolean probeNeedsNewPageRequest() {
    return !commit.hasEnded() && commit.bufferedRows().isEmpty();
  }

  /**
   * Advances the window by the registered fixed step, failing before any request leaves once the
   * advance would pass the registered offset bound (D05 §4.2): {@code offset + limit} must stay
   * within 10^8, so an out-of-bounds advance is a protocol failure with zero remote requests.
   */
  static long advanceOffset(long current, long limit) {
    long next = current + limit;
    if (current < 0 || next > MAX_OFFSET)
      throw new IllegalArgumentException("offset 推进超出登记上限，连续读取终止");
    return next;
  }

  private void fetchWindow() {
    if (commit.rowsRead() >= commit.maxRows())
      throw new PaginationBudgetFailure("已达总行数预算，连续读取终止；可调整登记预算或缩小范围后重试");
    long offset = nextOffset;
    nextOffset = advanceOffset(offset, protocol.limit());
    String url =
        transport.urlFor(
            protocol.offsetParam() + "=" + offset + "&" + protocol.limitParam() + "=" + protocol.limit());
    RemoteHttpClient.ControlledGet response = transport.fetch(url);
    transport.checkDeadline(); // a response received inside the budget can still cross the line before processing
    absorb(offset, response.body());
  }

  /**
   * Parses and validates one window response into a fully local candidate and commits it through
   * the transport's gate. Shape violations (non-JSON, non-object root, missing array field, a
   * window over the registered limit, a missing or non-boolean end marker, an empty window with
   * next, non-object items, a mismatched offset echo) throw before any state is touched. A short
   * window with {@code hasNext=true} is observable but — per the design's second observability
   * layer — is not escalated to a rejection: the next window still starts at the fixed
   * {@code offset + limit} boundary. The row budget and the duplicate fingerprint are
   * re-checked authoritatively inside the gate.
   */
  private void absorb(long offset, byte[] body) {
    Object scoped = HttpResponses.applyNamespace(HttpPaginationTransport.parseJson(body), namespace);
    if (!(scoped instanceof Map<?, ?>)) throw new IllegalArgumentException("API 响应不是 JSON 对象，无法解析分页协议");
    Object items = HttpResponses.resolve(scoped, protocol.itemsField());
    if (!(items instanceof List<?> list)) throw new IllegalArgumentException("分页数据字段不是数组，请核对登记的响应字段路径");
    if (list.size() > protocol.limit())
      throw new IllegalArgumentException("单窗返回 " + list.size() + " 行，超过登记窗口上限 " + protocol.limit());
    Object marker = HttpResponses.resolve(scoped, protocol.hasNextField());
    if (!(marker instanceof Boolean hasNext))
      throw new IllegalArgumentException("分页结束标记缺失或不是布尔值，无法确认结束状态");
    if (protocol.offsetEchoField() != null) requireExactOffsetEcho(body, offset);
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
   * Exact offset-echo verification: the echo is re-read from the raw response body with exact
   * numeric parsing and must be a number whose exact mathematical value equals the requested
   * offset — {@code 0}, {@code 0.0} and {@code 0e0} are all legal echoes of offset 0, while
   * fractional values, high-precision neighbours, out-of-range integers, huge magnitudes and
   * non-numbers are rejected, so a wrong window can never earn an end confirmation.
   */
  private void requireExactOffsetEcho(byte[] body, long offset) {
    Object echo =
        HttpResponses.resolve(
            HttpResponses.applyNamespace(HttpPaginationTransport.parseExactJson(body), namespace),
            protocol.offsetEchoField());
    if (!HttpPaginationTransport.integralEchoMatches(echo, offset))
      throw new IllegalArgumentException("服务端 offset 标与请求 offset 不一致（分页未前进或返回错窗口）");
  }
}
