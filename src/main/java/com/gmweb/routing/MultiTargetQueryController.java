package com.gmweb.routing;

import com.gmweb.datasource.DataContract.Filter;
import com.gmweb.datasource.DataContract.Sort;
import com.gmweb.routing.MultiTargetContract.DedupMode;
import com.gmweb.routing.MultiTargetContract.MultiTargetReadRequest;
import com.gmweb.routing.MultiTargetContract.ReadMode;
import com.gmweb.routing.MultiTargetContract.TargetRef;
import com.gmweb.routing.MultiTargetPlan.Summary;
import com.gmweb.web.ApiResponse;
import com.gmweb.web.DiagnosedResponse;
import java.util.List;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

/**
 * Thin HTTP adapter of the multi-target plan build. All planning, authorization and rejection semantics live in
 * {@link MultiTargetPlanner}; the dataset comes from the path so the body cannot restate it.
 *
 * <p>Rejections surface only the stable code and the fixed message; HTTP status is 403 for the authorization code and
 * 400 for every other rejection. Bodies carry no physical object, SQL or credential.</p>
 *
 * <p>The execution preview entry is separate: the old {@code /plan}, {@code /describe} and single-target
 * {@code /preview} entries never accept targets and keep their accepted semantics (H05-MULTI-TARGET-READ-EXECUTION).</p>
 *
 * <p>H07-QUERY-DIAGNOSTICS-MOUNT-IMPLEMENTATION: the three entries below ({@code /preview}, {@code /preview/next}
 * and the local rejection handler) return the diagnosed carrier with the caller-safe document mounted at the
 * top-level {@code diagnostics} field; every other entry of this controller keeps the plain envelope.</p>
 */
@RestController
@RequestMapping("/api/data-platform/read")
public class MultiTargetQueryController {
  private final MultiTargetPlanner planner;
  private final MultiTargetDescriber describer;
  private final MultiTargetReadRunner runner;

  /** Single injection constructor: Spring component discovery must have exactly one candidate (H05-DESCRIBE-WIRING-01). */
  public MultiTargetQueryController(MultiTargetPlanner planner, MultiTargetDescriber describer,
      MultiTargetReadRunner runner) {
    this.planner = planner;
    this.describer = describer;
    this.runner = runner;
  }

  /** Request payload of one plan build. Mode and dedup are absent: planning never describes. */
  public record PlanBody(List<TargetRef> targets, List<String> fields, List<Filter> filters, List<Sort> sort,
      int limit) {}

  /**
   * Describe payload. {@code mode} and {@code dedup} are required; only UNORDERED + NONE is accepted. A caller of
   * {@code /plan} is unchanged and does not reach a connector.
   */
  public record DescribeBody(List<TargetRef> targets, List<String> fields, List<Filter> filters, List<Sort> sort,
      int limit, ReadMode mode, DedupMode dedup, Long timeoutMillis) {}

  /**
   * Execution preview payload: the same explicit target shape as the describe payload plus the ORDERED-only
   * {@code stableKey} (1..3 distinct logical fields, design §3.2) and the ORDERED + EXPLICIT_KEY-only
   * {@code dedupKeys} (1..3 distinct logical fields, design §3.3). {@code timeoutMillis} bounds the shared deadline
   * of describe and every row fetch. The standalone describe payload stays UNORDERED-only and carries no stable key.
   */
  public record ExecuteBody(List<TargetRef> targets, List<String> fields, List<Filter> filters, List<Sort> sort,
      int limit, ReadMode mode, DedupMode dedup, List<String> stableKey, List<String> dedupKeys,
      Long timeoutMillis) {
    /** Accepted UNORDERED execution shape: no stable key is registered. */
    public ExecuteBody(List<TargetRef> targets, List<String> fields, List<Filter> filters, List<Sort> sort,
        int limit, ReadMode mode, DedupMode dedup, Long timeoutMillis) {
      this(targets, fields, filters, sort, limit, mode, dedup, null, timeoutMillis);
    }

    /** Accepted ORDERED + NONE execution shape: a stable key is registered and no dedup key exists. */
    public ExecuteBody(List<TargetRef> targets, List<String> fields, List<Filter> filters, List<Sort> sort,
        int limit, ReadMode mode, DedupMode dedup, List<String> stableKey, Long timeoutMillis) {
      this(targets, fields, filters, sort, limit, mode, dedup, stableKey, null, timeoutMillis);
    }
  }

  @PostMapping("/{id}/multi-target/plan")
  public ApiResponse<Summary> plan(@PathVariable long id, @RequestBody PlanBody body) {
    return ApiResponse.ok(MultiTargetPlan.summaryOf(planner.plan(
        new MultiTargetReadRequest(id, body.targets(), body.fields(), body.filters(), body.sort(), body.limit()))));
  }

  @PostMapping("/{id}/multi-target/describe")
  public ApiResponse<MultiTargetDescribeResult.Summary> describe(@PathVariable long id, @RequestBody DescribeBody body) {
    long timeout = body.timeoutMillis() == null ? 30_000L : body.timeoutMillis();
    MultiTargetDescribeResult result = describer.describe(new MultiTargetReadRequest(id, body.targets(), body.fields(),
        body.filters(), body.sort(), body.limit(), body.mode(), body.dedup()),
        java.time.Duration.ofMillis(timeout), new java.util.concurrent.atomic.AtomicBoolean());
    return ApiResponse.ok(MultiTargetDescribeResult.summaryOf(result));
  }

  /**
   * H05-MULTI-TARGET-READ-CONTINUATION (R1): the continuable open of one bounded execution preview. Describe and the
   * first page run under the shared deadline, cancellation and byte budgets exactly like the one-shot batch; a
   * delivered first page whose sources were not drained returns {@code planState=PREVIEW_PAGE} with a token/page
   * continuation pointer, and the same {@code planId} stays readable page by page through {@link #next}. The batch
   * never claims a complete read and is never exportable.
   */
  @PostMapping("/{id}/multi-target/preview")
  public DiagnosedResponse<MultiTargetReadResult> preview(@PathVariable long id, @RequestBody ExecuteBody body) {
    long timeout = body.timeoutMillis() == null ? 30_000L : body.timeoutMillis();
    MultiTargetReadResult result = runner.open(new MultiTargetReadRequest(id, body.targets(), body.fields(),
        body.filters(), body.sort(), body.limit(), body.mode(), body.dedup(), body.stableKey(), body.dedupKeys()),
        java.time.Duration.ofMillis(timeout), new java.util.concurrent.atomic.AtomicBoolean());
    return DiagnosedResponse.attach(ApiResponse.ok(result), QueryDiagnosticsFactory.forMultiTargetRead(result));
  }

  /** H05-MULTI-TARGET-READ-CONTINUATION (R1): payload of one continuation page: the token and its sequence position. */
  public record NextBody(String token, Integer page) {}

  /**
   * H05-MULTI-TARGET-READ-CONTINUATION (R1): the next page of the same frozen plan. The path id is not re-planned -
   * the token names one live session whose plan is already frozen; a wrong, replayed, skipped or expired pointer is
   * the stable 409 continuation code with zero lease and zero row query, and a foreign caller is the existing 403.
   *
   * <p>H05-CONTINUATION-DATASET-PATH-01: the path id is passed through and must match the session's frozen dataset
   * id - a token presented on a foreign dataset path is the same stable 409 continuation code, still with zero
   * lease and zero row query and no re-plan or re-describe.</p>
   */
  @PostMapping("/{id}/multi-target/preview/next")
  public DiagnosedResponse<MultiTargetReadResult> next(@PathVariable long id, @RequestBody NextBody body) {
    MultiTargetReadResult result = runner.nextPage(id, body.token(), body.page());
    return DiagnosedResponse.attach(ApiResponse.ok(result), QueryDiagnosticsFactory.forMultiTargetRead(result));
  }

  /**
   * H07-QUERY-DIAGNOSTICS-MOUNT-IMPLEMENTATION (R1): the status mapping and the failure envelope stay exactly
   * as accepted; the mount adds the diagnostics document only for the non-authorization codes. FORBIDDEN,
   * REBINDED and REVOKED carry no diagnostics at all (M-5/§5.2): the factory whitelist is untouched, the mount
   * simply never calls it for those codes - a cross-owner 403 keeps leaking nothing about the foreign session.
   */
  @ExceptionHandler(MultiTargetRejection.class)
  public ResponseEntity<DiagnosedResponse<Void>> rejected(MultiTargetRejection rejection) {
    HttpStatus status = rejection.reason() == MultiTargetRejection.Code.FORBIDDEN ? HttpStatus.FORBIDDEN
        : rejection.reason() == MultiTargetRejection.Code.CONTINUATION_INVALID ? HttpStatus.CONFLICT
        : HttpStatus.BAD_REQUEST;
    QueryDiagnosticsFactory.QueryDiagnostics diagnostics =
        rejection.reason() == MultiTargetRejection.Code.FORBIDDEN
        || rejection.reason() == MultiTargetRejection.Code.REBINDED
        || rejection.reason() == MultiTargetRejection.Code.REVOKED
            ? null : QueryDiagnosticsFactory.forMultiTargetRejection(rejection);
    return ResponseEntity.status(status).body(
        DiagnosedResponse.attach(ApiResponse.failure(rejection.code(), rejection.getMessage(), false), diagnostics));
  }
}
