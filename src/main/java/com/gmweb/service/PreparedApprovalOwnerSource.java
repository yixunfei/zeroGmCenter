package com.gmweb.service;

import com.gmweb.approvaltarget.owner.ApprovalOwnerSnapshot.Kind;
import java.text.Normalizer;
import java.util.Objects;

/** Bounded semantic metadata only; constructing it does not authenticate a source. */
final class PreparedApprovalOwnerSource {
  private final Kind kind;
  private final String sourceId, scopeId, epoch, digest;
  private final long semanticGeneration;

  private PreparedApprovalOwnerSource(Kind kind, String sourceId, String scopeId,
      String epoch, long semanticGeneration, String digest) {
    this.kind = kind;
    this.sourceId = sourceId;
    this.scopeId = scopeId;
    this.epoch = epoch;
    this.semanticGeneration = semanticGeneration;
    this.digest = digest;
  }

  /** Checks shape only. Future trusted reads must authenticate and finish before copying. */
  static PreparedApprovalOwnerSource structurallyChecked(Kind kind, String sourceId,
      String scopeId, String epoch, long semanticGeneration, String digest) {
    if (kind == null || !valid(sourceId, 64) || !valid(scopeId, 512)
        || !valid(epoch, 64) || semanticGeneration <= 0 || !valid(digest, 64)) {
      throw new IllegalArgumentException("PREPARED_VALUES_INVALID", null);
    }
    return new PreparedApprovalOwnerSource(kind, sourceId, scopeId, epoch, semanticGeneration, digest);
  }

  private static boolean valid(String value, int limit) {
    return value != null && !value.isEmpty() && value.length() <= limit
        && Normalizer.isNormalized(value, Normalizer.Form.NFC)
        && value.codePoints().noneMatch(c -> (c >= Character.MIN_SURROGATE && c <= Character.MAX_SURROGATE)
            || Character.isWhitespace(c) || Character.isSpaceChar(c) || Character.isISOControl(c));
  }

  Kind kind() { return kind; }
  String sourceId() { return sourceId; }
  String scopeId() { return scopeId; }
  String epoch() { return epoch; }
  long semanticGeneration() { return semanticGeneration; }
  String digest() { return digest; }

  @Override public boolean equals(Object other) {
    if (!(other instanceof PreparedApprovalOwnerSource that)) return false;
    return kind == that.kind && semanticGeneration == that.semanticGeneration
        && sourceId.equals(that.sourceId) && scopeId.equals(that.scopeId)
        && epoch.equals(that.epoch) && digest.equals(that.digest);
  }
  @Override public int hashCode() {
    return Objects.hash(kind, sourceId, scopeId, epoch, semanticGeneration, digest);
  }
  @Override public String toString() { return "PreparedApprovalOwnerSource"; }
}
