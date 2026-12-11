package com.gmweb.routing;

import com.gmweb.routing.MultiTargetContract.DedupMode;
import com.gmweb.routing.MultiTargetContract.ReadMode;
import java.util.List;
import java.util.Map;

/**
 * One bounded single-shot preview batch of an explicitly planned multi-target read
 * (H05-MULTI-TARGET-READ-EXECUTION, design r6 §1.3/§3.1).
 *
 * <p>The batch is deliberately restricted: it proves nothing complete. {@code hasMore} is true only when a real
 * probe row was fetched from a target cursor; a false value certifies only that the bounded window of that target
 * was drained. {@code exportable} is always false and this endpoint supports no continuation: the caller must not
 * treat the batch as a page of a full export. Call facts are the real cumulative counters of the execution
 * (fields calls, ORDERED uniqueness evidence queries, lease attempts, dispatches, row queries and raw rows including
 * probe rows).</p>
 *
 * <p>The EXPLICIT_KEY facts (design §3.3) report the dedup decision of one execution: the registered logical
 * {@code dedupKeys}, the admitted distinct-key count {@code seenKeys} and their cumulative encoded bytes
 * {@code seenKeyBytes}, the rows dropped as duplicates on the commit path {@code dedupDropped} and the probe
 * candidates dropped as duplicates on the probe path {@code dedupProbeDropped}; every one of them stays zero or
 * empty for a {@code NONE} execution.</p>
 */
public record MultiTargetReadResult(
    String planId,
    ReadMode mode,
    DedupMode dedup,
    String planState,
    int fieldsCalls,
    int uniquenessCalls,
    int leaseAttempts,
    int dispatches,
    int rowQueries,
    int rawRows,
    int rawBytes,
    int outputRows,
    int outputBytes,
    List<String> logicalOutput,
    List<Map<String, Object>> rows,
    boolean hasMore,
    String completeness,
    boolean exportable,
    boolean continuationSupported,
    List<TargetReadSummary> targets,
    List<String> dedupKeys,
    long seenKeys,
    long seenKeyBytes,
    long dedupDropped,
    long dedupProbeDropped,
    Continuation continuation,
    int totalOutputRows) {

  public MultiTargetReadResult {
    logicalOutput = List.copyOf(logicalOutput);
    rows = List.copyOf(rows);
    targets = List.copyOf(targets);
    dedupKeys = List.copyOf(dedupKeys);
  }

  /** The accepted pre-DEDUP shape: no explicit keys, no seen-key state and no dropped duplicates. */
  public MultiTargetReadResult(String planId, ReadMode mode, DedupMode dedup, String planState, int fieldsCalls,
      int uniquenessCalls, int leaseAttempts, int dispatches, int rowQueries, int rawRows, int rawBytes,
      int outputRows, int outputBytes, List<String> logicalOutput, List<Map<String, Object>> rows, boolean hasMore,
      String completeness, boolean exportable, boolean continuationSupported, List<TargetReadSummary> targets) {
    this(planId, mode, dedup, planState, fieldsCalls, uniquenessCalls, leaseAttempts, dispatches, rowQueries,
        rawRows, rawBytes, outputRows, outputBytes, logicalOutput, rows, hasMore, completeness, exportable,
        continuationSupported, targets, List.of(), 0L, 0L, 0L, 0L, null, outputRows);
  }

  /** The accepted pre-CONTINUATION one-shot shape: no page continuation, one batch is the whole plan. */
  public MultiTargetReadResult(String planId, ReadMode mode, DedupMode dedup, String planState, int fieldsCalls,
      int uniquenessCalls, int leaseAttempts, int dispatches, int rowQueries, int rawRows, int rawBytes,
      int outputRows, int outputBytes, List<String> logicalOutput, List<Map<String, Object>> rows, boolean hasMore,
      String completeness, boolean exportable, boolean continuationSupported, List<TargetReadSummary> targets,
      List<String> dedupKeys, long seenKeys, long seenKeyBytes, long dedupDropped, long dedupProbeDropped) {
    this(planId, mode, dedup, planState, fieldsCalls, uniquenessCalls, leaseAttempts, dispatches, rowQueries,
        rawRows, rawBytes, outputRows, outputBytes, logicalOutput, rows, hasMore, completeness, exportable,
        continuationSupported, targets, dedupKeys, seenKeys, seenKeyBytes, dedupDropped, dedupProbeDropped,
        null, outputRows);
  }

  /**
   * The restricted success state of this single-shot endpoint: the bounded preview ended. It does not mean the
   * sources were exhausted, so it is neither a partial success nor a page of a full export; {@code READING} is not
   * reachable here because no session survives the response.
   */
  public static final String PLAN_STATE_PREVIEW_FINISHED = "PREVIEW_FINISHED";

  /**
   * H05-MULTI-TARGET-READ-CONTINUATION R1: the delivered state of one continuable page. The plan is not ended -
   * exactly one live same-planId continuation session owns the frozen plan, budgets and page order, and the next
   * page is reachable only through the returned token at the exact sequence position.
   */
  public static final String PLAN_STATE_PREVIEW_PAGE = "PREVIEW_PAGE";

  /** The caller-visible page pointer of a delivered continuable page: the opaque token and the page sequence. */
  public record Continuation(String token, int page, int nextPage) {}

  /** A restricted preview batch: the only completeness this endpoint may ever claim. */
  public static final String COMPLETENESS_BOUNDED_PREVIEW = "BOUNDED_PREVIEW";

  /** Per-target outcome of the batch. A target that never entered the row phase is {@code NOT_RUN}. */
  public enum TargetReadState { READ, NOT_RUN, FAILED, CANCELLED }

  /** One target's batch facts without physical detail: call counters, committed rows and the real probe answer. */
  public record TargetReadSummary(int ordinal, TargetReadState state, int fieldsCalls, int rowQueries, int rows,
      boolean hasMore) {}
}
