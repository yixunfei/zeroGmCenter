package com.gmweb.queryexecution;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.gmweb.datasource.*;
import com.gmweb.datasource.DataContract.*;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;

/** Security is re-evaluated for each batch, including after any remote read. */
public final class DatasetStream implements AutoCloseable {
  public record Batch(
      List<Field> fields, List<Map<String, Object>> rows, boolean hasMore, String consistency) {}

  private static final ObjectMapper JSON = new ObjectMapper().findAndRegisterModules();
  private final ConnectorSessions.Lease lease;
  private final QueryCursor cursor;
  private final Runnable guard;
  private final ExecutionPolicyGuard policy;
  private final Runnable releasePermit;
  private final AtomicBoolean closed = new AtomicBoolean();
  private Map<String, Object> pending;
  private long rows;
  /** Set when the last delivered batch ended (hasMore=false); never set by an early close. */
  private boolean completeConfirmed;

  DatasetStream(
      ExecutionPolicyGuard policy,
      ConnectorSessions.Lease lease,
      QueryCursor cursor,
      Runnable guard,
      Runnable releasePermit) {
    this.lease = lease;
    this.cursor = cursor;
    this.guard = guard;
    this.policy = policy;
    this.releasePermit = releasePermit;
  }

  public void validate() {
    policy.validate(guard);
  }

  public synchronized Batch next(int size, long rowBudget) throws Exception {
    if (closed.get()) throw new IllegalStateException("查询会话已关闭，请重新运行");
    if (size < 1 || size > 200) throw new IllegalArgumentException("每页应为 1–200 行");
    validate();
    List<Map<String, Object>> result = new ArrayList<>();
    long bytes = 0;
    while (result.size() < size) {
      Map<String, Object> raw = pending != null ? pending : readNext();
      pending = null;
      if (raw == null) break;
      if (closed.get() || Thread.currentThread().isInterrupted())
        throw new IllegalStateException("查询已取消");
      if (++rows > rowBudget) throw new IllegalArgumentException("查询达到总行数预算，请缩小范围后重试");
      bytes += JSON.writeValueAsBytes(raw).length;
      if (bytes > 1_000_000) throw new IllegalArgumentException("单页超过 1 MB，请减少字段或每页行数");
      result.add(raw);
    }
    // At a full batch the lookahead discovers the pending row. When the caller's row budget is
    // exactly reached, that lookahead must never cost a new page request: cursors that would need
    // one fail here instead of reporting an unconfirmed complete read. Cursors that can answer
    // locally keep the lookahead-then-decide semantics, so a read ending exactly at the budget
    // still returns its complete final batch.
    if (result.size() == size) {
      if (rows >= rowBudget && cursor.probeNeedsNewPageRequest())
        throw new IllegalArgumentException("查询达到总行数预算，请缩小范围后重试");
      pending = readNext();
    }
    if (closed.get()) throw new IllegalStateException("查询已取消");
    if (pending != null && rows >= rowBudget)
      throw new IllegalArgumentException("查询达到总行数预算，请缩小范围后重试");
    validate();
    var projected = policy.project(result);
    Batch batch = new Batch(projected.fields(), projected.rows(), pending != null, cursor.consistency());
    boolean sourceComplete = false;
    if (!batch.hasMore()) {
      sourceComplete = cursor.confirmsCompleteRead();
      close();
    }
    // Resource release can block on the source. Check current authority before delivering the batch.
    validate();
    completeConfirmed = sourceComplete;
    return batch;
  }

  /**
   * Whether the terminal batch ended at a cursor-confirmed complete read. It is false until a
   * batch reports {@code hasMore=false}, and stays false when the read failed, was cancelled or
   * was closed early — publishers of full results must refuse success in that case.
   */
  public synchronized boolean confirmedComplete() {
    return completeConfirmed;
  }

  /**
   * A trusted registered-pagination budget termination keeps its fixed, safe reason through the
   * stream boundary; every other cursor failure stays masked as a generic connection failure so
   * driver, URL or credential details never reach the client.
   */
  private Map<String, Object> readNext() {
    try {
      return cursor.next();
    } catch (PaginationBudgetFailure budget) {
      throw budget;
    } catch (Exception failure) {
      throw SourceReadFailure.safe(failure);
    }
  }

  @Override
  public void close() {
    if (!closed.compareAndSet(false, true)) return;
    try {
      cursor.close();
    } catch (Exception ignored) {
      /* Do not expose connection details on close failure. */
    } finally {
      try {
        lease.close();
      } finally {
        releasePermit.run();
      }
    }
  }
}
