package com.gmweb.routing.cache;

import com.gmweb.datasource.DataContract.ReadResult;
import com.gmweb.routing.DatasetQueryPlanner;
import com.gmweb.routing.RoutingContract.ExecutionStamp;
import com.gmweb.routing.cache.PreviewCacheValueCodec.Classification;
import com.gmweb.routing.cache.PreviewCacheValueCodec.OutcomeKind;
import com.gmweb.routing.cache.PreviewCacheValueCodec.Payload;
import java.time.Instant;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

/**
 * H07-PREVIEW-CACHE-REUSE: the immutable publication carrier binding one completed preview
 * computation's shareable result with its real evidence (approved design r9 §2.2–2.4/§3,
 * publication slice). One instance represents exactly one computation that already passed
 * the AEF A/E/F protocol: the frozen shareable classification/payload, the complete
 * execution stamp that passed the F comparison, the S_F snapshot, the canonical key K built
 * from that same begin frame's frozen material, the explicit tenant and subject scope, and
 * nothing else. It never carries the local O3 response, unmapped source rows or the original
 * mutable request.
 *
 * <p>Provenance is structural, not declarative: the only construction path is the
 * package-private {@link #fromOutcome(long, String, PreviewCacheComputation.Outcome)}, which
 * derives everything from a real {@link PreviewCacheComputation.Outcome} and the
 * {@link PreviewCacheComputation.RequestFrame} that outcome privately retains. There is no
 * public constructor and no factory that staples an arbitrary payload onto an arbitrary
 * snapshot, so a "verified" publication cannot be forged by callers; the frame used for key
 * construction is always the frame of that very begin call, never an externally supplied one.
 * The caller supplies only the tenant/subject scope, and the subject must equal that
 * computation's own actor. The real SecurityContextHolder/TenantContext three-way guard
 * belongs to the future entry orchestration and is deliberately not claimed here.
 *
 * <p>O1/O2 keep the complete frozen payload and the same-computation evidence; O3 keeps the
 * evidence but no payload ({@link #payload()} is absent, {@link #toResponse()} refuses).
 * {@code stamp.versions} is defensively copied into an unmodifiable map. The result schema
 * participates only through the existing key's ordered name/type contract; nativeType and
 * nullable stay out of the key exactly as before. {@link #toString()} prints the outcome kind
 * and the key digest only — never the subject, the request, the policy content or any row.
 */
public final class PreviewCachePublication {

  private final long tenant;
  private final String subject;
  private final PreviewCacheKey key;
  private final ExecutionStamp stamp;
  private final PreviewCachePolicySnapshot policySnapshot;
  private final Classification classification;
  private final Instant fetchedAt;

  private PreviewCachePublication(long tenant, String subject, PreviewCacheKey key,
      ExecutionStamp stamp, PreviewCachePolicySnapshot policySnapshot, Classification classification, Instant fetchedAt) {
    this.tenant = tenant;
    this.subject = subject;
    this.key = key;
    this.stamp = stamp;
    this.policySnapshot = policySnapshot;
    this.classification = classification;
    this.fetchedAt = fetchedAt;
  }

  /**
   * Sole trusted construction path: derives the publication from one real completed outcome.
   * The key is built from the outcome's own originating frame (its A stamp, its bound frozen
   * request, its dataset and its S_A evidence), so an externally supplied frame can never be
   * mixed with another computation's outcome. The subject scope must equal that computation's
   * actor; the outcome's stamp and S_F are re-checked against the frame's A evidence here —
   * the AEF protocol already proved them, this is the carrier's own defensive re-verification,
   * never a re-run of the computation. Any mismatch fails closed with a fixed message that
   * leaks no policy content, subject or data values.
   */
  static PreviewCachePublication fromOutcome(long tenant, String subject,
      PreviewCacheComputation.Outcome outcome) {
    Objects.requireNonNull(subject, "subject is required");
    Objects.requireNonNull(outcome, "outcome is required");
    PreviewCacheComputation.RequestFrame frame = outcome.origin();
    if (frame == null) {
      throw new IllegalArgumentException("完成结果未绑定其计算帧，无法发布");
    }
    if (!subject.equals(frame.actor())) {
      throw new IllegalArgumentException("发布主体必须与该次计算的 actor 一致");
    }
    // The frozen plan also carries the resolved physical scope used by the source read.
    PreviewCacheKey key = PreviewCacheKey.canonical(tenant, subject, frame.planA(),
        frame.request(), frame.snapshotA());
    // The outcome's F stamp and S_F must still match this frame's A evidence; the AEF
    // complete() proved it, this re-check keeps the carrier honest if that ever drifts.
    DatasetQueryPlanner.requireSame(frame.planA().summary().stamp(), outcome.stamp());
    if (!frame.snapshotA().sameAs(outcome.policySnapshot())) {
      throw new IllegalStateException("完成结果的策略证据与该次帧证据不一致，无法发布");
    }
    Classification classification = outcome.classification();
    Objects.requireNonNull(classification, "classification is required");
    if (classification.kind() == OutcomeKind.NOT_SHAREABLE) {
      if (classification.payload() != null) {
        throw new IllegalArgumentException("O3 结果不允许携带任何可共享载荷");
      }
    } else {
      Objects.requireNonNull(classification.payload(), "O1/O2 结果必须携带完整冻结载荷");
    }
    return new PreviewCachePublication(tenant, subject, key,
        defensiveStamp(outcome.stamp()), outcome.policySnapshot(), classification, outcome.fetchedAt());
  }

  /** Deep-enough defensive copy of the stamp: fresh unmodifiable versions map. */
  private static ExecutionStamp defensiveStamp(ExecutionStamp stamp) {
    Map<String, Long> versions = new LinkedHashMap<>();
    for (Map.Entry<String, Long> entry : stamp.versions().entrySet()) {
      versions.put(entry.getKey(), entry.getValue());
    }
    return new ExecutionStamp(stamp.datasetId(), stamp.routeId(), stamp.bindingId(),
        stamp.connectionId(), Collections.unmodifiableMap(versions));
  }

  /** The tenant scope this publication was bound to; verified against Slot ownership. */
  public long tenant() { return tenant; }

  /** The subject scope; proven equal to the computation's actor at construction. */
  public String subject() { return subject; }

  /** The canonical key K built from the originating begin frame's frozen material. */
  public PreviewCacheKey key() { return key; }

  /** Complete execution stamp of the computation (F-verified, equals the A stamp); versions are unmodifiable. */
  public ExecutionStamp stamp() { return stamp; }

  /** The S_F captured by the computation; content-equal with the frame's S_A by protocol. */
  public PreviewCachePolicySnapshot policySnapshot() { return policySnapshot; }

  /** The real codec outcome kind O1/O2/O3 of the underlying classification. */
  public OutcomeKind kind() { return classification.kind(); }

  /** True exactly for O1/O2, which carry the complete frozen shareable payload. */
  public boolean hasPayload() { return classification.kind() != OutcomeKind.NOT_SHAREABLE; }

  /** True exactly for O1: the payload also passed the storage limits and may enter the store. */
  public boolean storageEligible() { return classification.kind() == OutcomeKind.STOREABLE; }

  /**
   * The complete frozen payload for O1/O2; always absent for O3. The payload itself is the
   * codec's immutable freeze — rows, fields and every cell are unmodifiable.
   */
  public Payload payload() { return classification.payload(); }
  Instant fetchedAt() { return fetchedAt; }

  /**
   * Response projection through the real codec: a fresh five-component ReadResult on every
   * call, historical elapsedMs (legal 0 included) passed through unchanged. O3 refuses — it
   * has nothing shareable to project.
   */
  public ReadResult toResponse() {
    if (classification.kind() == OutcomeKind.NOT_SHAREABLE) {
      throw new IllegalStateException("O3 结果无可共享载荷，不能投影响应");
    }
    return classification.payload().toResponse();
  }

  /** Kind and key digest only; subject, request, policy content and rows are never printed. */
  @Override
  public String toString() {
    return "PreviewCachePublication[kind=" + classification.kind() + ", key=" + key.id() + "]";
  }
}
