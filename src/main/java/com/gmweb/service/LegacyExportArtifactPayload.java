package com.gmweb.service;

/**
 * Encoded artifact-facts payload and its digest.
 *
 * <p>The digest covers exactly {@link #copyPayload()} and is deliberately outside the payload, so it
 * never hashes itself. The payload bytes are copied in and out; a caller cannot change what was
 * hashed by mutating an array it still holds.
 */
public final class LegacyExportArtifactPayload {
  private final byte[] payload;
  private final String sha256;

  LegacyExportArtifactPayload(byte[] payload, String sha256) {
    this.payload = payload.clone();
    this.sha256 = sha256;
  }

  public byte[] copyPayload() {
    return payload.clone();
  }

  public int length() {
    return payload.length;
  }

  public String sha256() {
    return sha256;
  }

  @Override
  public String toString() {
    return "LegacyExportArtifactPayload[length=" + payload.length + ", sha256=" + sha256 + "]";
  }
}
