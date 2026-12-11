package com.gmweb.approvaltarget.owner;

import java.time.Instant;
import static com.gmweb.approvaltarget.owner.ApprovalOwnerSnapshot.*;

/** Trusted adapter contracts, not caller assertions. No usable production adapter is supplied. */
public final class ApprovalOwnerSnapshotSpi {
  private ApprovalOwnerSnapshotSpi() {}
  /** Authenticate the complete envelope, including kind, instance, boot and this cycle's nonce,
   * source/tenant+scope manifest, digest over ALL facts, completeness and lease/write-fence promise.
   * A nonce is not credentials or proof of identity. Prove epoch registration,
   * continuity/parent or authenticated bootstrap (including recovery of an already persisted mark).
   * Every initially closed or invalidated slot requires a new authenticated bootstrap; CONTINUOUS
   * is valid only after that slot has successfully published its bootstrap in this process.
   * For NETWORK, authenticate the complete range, all table references and full canonical tables
   * (including every prefix and class) in the payload, and verify each declared table digest
   * against its canonical content under the registered protocol.
   * A Root/Lease/Challenge with plausible fields is NOT evidence. No publication callbacks.
   */
  public interface Admission { AdmissionMode authenticate(Challenge cycle, Root candidate, Root continuous, Mark persisted); }
  /**
   * Trusted control-plane verification of this exact proof and challenge: issuer and purpose,
   * CONFIG kind, complete tenant/scope/ref domain and payload digest, source/epoch/generation,
   * instance, boot and this cycle's nonce, original lease, and source fence-before-write promise.
   * Authenticate the entire envelope; the nonce itself is not credentials or proof of identity.
   * A bootstrap proves
   * registration, complete range and fencing of the old range. It must also verify authoritative
   * durable revision history: revisions may not be reused after Absent/Invalid, scope removal,
   * earlier generations or a restart. Insufficient proof must throw. Local decoding/comparison
   * complements this contract; neither values nor this interface provide an authority by themselves.
   * New boot authenticity needs independent authority; changing a boot string in a living process
   * is not a restart. This local seam supplies no signature verification, envelope parsing, durable
   * watermark, trusted Clock, source ACK or deployment registration.
   */
  public interface ConfigAdmission {
    AdmissionMode authenticate(Challenge cycle, Root candidate, ConfigProof proof, Root continuous, ConfigMark persisted);
  }
  /** Only the controlled Admission adapter may attest a bootstrap. */
  public enum AdmissionMode { CONTINUOUS, BOOTSTRAP; @Override public String toString() { return "OwnerAdmissionMode"; } }
  /** Local nonblocking authenticated UTC bounds with controlled error/drift, boot-local monotonic
   * nonnegative tick. Unknown/suspend/unbounded drift must throw. Never a wall-clock TTL.
   */
  public interface Clock { Bounds nowBounds(); }
  /** Protected durable atomic CAS, source/kind AND complete tenant/scope bound. Never lower a mark.
   * Atomic batch covers every tenant; retain durable per-tenant rollback floors even on scope removal.
   * Same mark recovery requires Admission's new-boot proof. Protect against backup rollback.
   * null load means authenticated empty durable slot, NOT outage. Outage throws.
   * No real DB/file persistence, rollback protection or multi-instance acceptance supplied here.
   */
  public interface HighWatermark {
    Mark load(Kind kind);
    boolean compareAndAdvance(Kind kind, Mark expected, Mark next);
  }
  /** Independent protected CAS atomically stores mark and complete semantic bytes. It retains
   * per-tenant rollback floors across scope changes, protects against restoration rollback, and
   * returns null only for an authenticated empty slot. No production implementation is supplied. */
  public interface ConfigHighWatermark {
    ConfigMark loadConfig();
    boolean compareAndAdvanceConfig(ConfigMark expected, ConfigMark next);
  }
  public record ConfigMark(Mark mark, ConfigPayload semanticPayload) {
    public ConfigMark { OwnerInput.required(mark); OwnerInput.required(semanticPayload); }
    @Override public String toString() { return "ConfigMark"; }
  }
  public record Bounds(Instant lower, Instant upper, long tick, String timeBase) {
    public Bounds {
      OwnerInput.required(lower); OwnerInput.required(upper); OwnerInput.version(timeBase);
      if (upper.isBefore(lower) || tick < 0) throw OwnerInput.invalid();
    }
    @Override public String toString() { return "OwnerTimeBounds"; }
  }
  public record Mark(String sourceId, String epoch, long generation, String digest,
      java.util.Map<Long, String> scopes) {
    public Mark {
      OwnerInput.version(sourceId); OwnerInput.version(epoch); OwnerInput.positive(generation);
      OwnerInput.version(digest);
      if (scopes == null || scopes.isEmpty() || scopes.size() > 64) throw OwnerInput.invalid();
      for (var e : scopes.entrySet()) { OwnerInput.positive(e.getKey()); OwnerInput.text(e.getValue(), 512); }
      scopes = java.util.Map.copyOf(scopes);
    }
    @Override public String toString() { return "OwnerHighWatermark"; }
  }
  /** Store-created local cycle; identity checked by store. The nonce is not a source proof. */
  public static final class Challenge {
    private final Kind kind;
    private final String instanceId, bootNonce, nonce;
    private Challenge(Kind kind, String instanceId, String bootNonce, String nonce) {
      this.kind = kind; this.instanceId = instanceId; this.bootNonce = bootNonce; this.nonce = nonce;
    }
    static Challenge create(Kind kind, String instanceId, String bootNonce, String nonce) {
      return new Challenge(kind, instanceId, bootNonce, nonce);
    }
    public Kind kind() { return kind; }
    public String instanceId() { return instanceId; }
    public String bootNonce() { return bootNonce; }
    /** 32 random bytes in unpadded base64url (43 characters), for envelope binding only. */
    public String nonce() { return nonce; }
    @Override public String toString() { return "OwnerAuthenticationCycle"; }
  }
  static final class UnavailableAdmission implements Admission {
    public AdmissionMode authenticate(Challenge c, Root r, Root a, Mark m) { throw new OwnerSnapshotException(); }
    @Override public String toString() { return "UnavailableOwnerAdmission"; }
  }
  static final class UnavailableConfigAdmission implements ConfigAdmission {
    public AdmissionMode authenticate(Challenge c, Root r, ConfigProof p, Root a, ConfigMark m) {
      throw new OwnerSnapshotException();
    }
    @Override public String toString() { return "UnavailableConfigAdmission"; }
  }
  static final class UnavailableConfigHighWatermark implements ConfigHighWatermark {
    public ConfigMark loadConfig() { throw new OwnerSnapshotException(); }
    public boolean compareAndAdvanceConfig(ConfigMark e, ConfigMark n) { throw new OwnerSnapshotException(); }
    @Override public String toString() { return "UnavailableConfigHighWatermark"; }
  }
  static final class UnavailableClock implements Clock {
    public Bounds nowBounds() { throw new OwnerSnapshotException(); }
    @Override public String toString() { return "UnavailableOwnerClock"; }
  }
  static final class UnavailableHighWatermark implements HighWatermark {
    public Mark load(Kind k) { throw new OwnerSnapshotException(); }
    public boolean compareAndAdvance(Kind k, Mark e, Mark n) { throw new OwnerSnapshotException(); }
    @Override public String toString() { return "UnavailableOwnerHighWatermark"; }
  }
}


