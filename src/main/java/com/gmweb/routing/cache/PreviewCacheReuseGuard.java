package com.gmweb.routing.cache;

import com.gmweb.datasource.DataContract.ReadResult;
import com.gmweb.routing.DatasetFieldAccess;
import com.gmweb.routing.DatasetQueryPlanner;
import com.gmweb.routing.DatasetQueryPlanner.Prepared;
import com.gmweb.service.FieldPolicyService;
import java.util.Objects;

/**
 * H07-PREVIEW-CACHE-REUSE: the single-responsibility reuse gate a future HIT or waiter calls
 * before any shared result is output (approved design r9 §2.4, §2.2 steps 6/8w). It receives
 * this request's own begin frame, its explicit tenant/subject scope and the evidence-bound
 * publication candidate handed over by the coordinator — never an external "already
 * rechecked" verdict. It performs no source read, no re-mapping and no re-freezing: it holds
 * no data access at all, so a zero-source-read is structural, not behavioral.
 *
 * <p>Order of proof. First the candidate is proven to belong to this very request: the
 * subject must equal the frame's own computation actor, the candidate's tenant and subject
 * must equal the caller's scope, and the canonical key rebuilt from this request's frozen
 * begin frame (its A stamp, bound request, dataset and S_A evidence) must equal the
 * candidate's key — a candidate from another request, tenant or subject is refused here,
 * before any policy comparison, so nobody can smuggle a foreign candidate past on matching
 * policy alone. The candidate's S_F must also be content-equal (sameAs) with this request's
 * S_A, closing the A→B evidence relationship against a silently swapped policy candidate.
 *
 * <p>Then the real frame-B recheck: a genuinely new {@link DatasetQueryPlanner#prepare} on
 * the frame's own datasetId and frozen request (real authorization, QuerySafety, routing,
 * stamp), {@link DatasetQueryPlanner#requireSame} of this request's A stamp against the B
 * stamp and of the B stamp against the candidate's stored stamp — the comparison sides are
 * always two different observations, never one prepare's product against itself. A fresh
 * capture S_B is taken independently on the B plan's dataset and must be sameAs-equal with
 * the candidate's S_F over the complete field set and every VIEW and SEARCH decision
 * component (allowed/masked/maskPattern/reason) — a fingerprint match alone is never
 * accepted. Finally the canonical key rebuilt from B must equal the candidate's key.
 * This checks the result schema and resolved scope even if the stamp and policy stayed equal.
 *
 * <p>Failure closure: every prepare, authorization, capture or comparison failure propagates
 * with its real exception or a fixed message that leaks no policy or data content; the
 * candidate is never output, the store entry is never deleted, there is no source fallback,
 * no takeover and no retry. A success returns only the narrow {@link Reused} handle produced
 * by this gate — there is no shared global flag that would let any later request skip its
 * own B. Response projection goes through the real codec and keeps the five components with
 * the historical elapsedMs (legal 0 included) passed through unchanged.
 *
 * <p>This slice is deliberately unwired: no SecurityContextHolder/TenantContext read, no
 * HTTP identity proof, no role split and no cancellation origin — the caller passes the
 * tenant/subject scope explicitly and owns the commitDelivery/releaseWaiter choreography
 * around the gate.
 */
public final class PreviewCacheReuseGuard {

  private final DatasetQueryPlanner planner;
  private final DatasetFieldAccess fields;
  private final FieldPolicyService policies;

  /**
   * Real planner, field access and policy service; the gate itself owns no data access, so
   * it can never read a source.
   */
  public PreviewCacheReuseGuard(DatasetQueryPlanner planner, DatasetFieldAccess fields,
      FieldPolicyService policies) {
    this.planner = Objects.requireNonNull(planner, "planner is required");
    this.fields = Objects.requireNonNull(fields, "field access is required");
    this.policies = Objects.requireNonNull(policies, "policy service is required");
  }

  /**
   * Runs this request's own frame-B recheck over the coordinator's bound candidate. Fixed
   * messages below deliberately carry no policy, subject or data content.
   */
  public Reused review(long tenant, String subject, PreviewCacheComputation.RequestFrame frame,
      PreviewCachePublication candidate) {
    Objects.requireNonNull(subject, "subject is required");
    Objects.requireNonNull(frame, "frame is required");
    Objects.requireNonNull(candidate, "candidate is required");
    if (frame.getClass() != PreviewCacheComputation.RequestFrame.class) {
      throw new IllegalArgumentException("未知的请求帧类型");
    }
    // 1. The candidate belongs to this request — proven before any policy comparison.
    if (!subject.equals(frame.actor())) {
      throw new IllegalArgumentException("复核主体必须与本请求计算 actor 一致");
    }
    if (candidate.tenant() != tenant) {
      throw new IllegalArgumentException("候选租户与本请求范围不符");
    }
    if (!candidate.subject().equals(subject)) {
      throw new IllegalArgumentException("候选主体与本请求范围不符");
    }
    if (!candidate.hasPayload()) {
      throw new IllegalArgumentException("候选不携带可共享载荷");
    }
    // The key rebuilt from this request's own frozen frame must equal the candidate's key.
    PreviewCacheKey keyA = PreviewCacheKey.canonical(tenant, subject, frame.planA(),
        frame.request(), frame.snapshotA());
    if (!keyA.equals(candidate.key())) {
      throw new IllegalArgumentException("候选键与本请求冻结帧不符");
    }
    // The candidate's evidence relationship to this request's A capture must hold.
    if (!candidate.policySnapshot().sameAs(frame.snapshotA())) {
      throw new IllegalStateException("候选策略证据与本请求 A 帧证据不一致");
    }
    // 2. Frame B: a genuinely new prepare on the frame's own datasetId and frozen request.
    Prepared planB = planner.prepare(frame.datasetId(), frame.request());
    DatasetQueryPlanner.requireSame(frame.planA().summary().stamp(), planB.summary().stamp());
    DatasetQueryPlanner.requireSame(planB.summary().stamp(), candidate.stamp());
    // 3. Independent fresh capture S_B on the B plan's dataset; complete sameAs comparison.
    PreviewCachePolicySnapshot snapshotB = PreviewCachePolicySnapshot.capture(
        planB.dataset(), frame.request(), fields, policies);
    if (!snapshotB.sameAs(candidate.policySnapshot())) {
      throw new IllegalStateException("复核期间字段策略发生变化，已放弃共享结果");
    }
    // 4. The key also checks the result schema and the resolved scope of the current plan.
    PreviewCacheKey keyB = PreviewCacheKey.canonical(tenant, subject, planB, frame.request(), snapshotB);
    if (!keyB.equals(candidate.key())) {
      throw new IllegalStateException("复核结果模式与候选构键模式不符，或物理范围发生变化");
    }
    return new Reused(candidate);
  }

  /**
   * The narrow per-request reuse verdict this gate produces. It exposes exactly one
   * projection through the real codec; the underlying publication, its payload and its
   * evidence stay private to this handle. No global state is touched, so no later request
   * can skip its own B on the strength of this success.
   */
  public static final class Reused {
    private final PreviewCachePublication source;

    private Reused(PreviewCachePublication source) {
      this.source = source;
    }

    /**
     * Fresh five-component response projection with the historical elapsedMs (legal 0
     * included) passed through unchanged — never recomputed into this request's time.
     */
    public ReadResult toResponse() {
      return source.toResponse();
    }
  }
}
