package com.gmweb.approvaltarget.owner;

/** Separate exact-version API; no generic String resolution or secret implementation is supplied. */
public interface ApprovalExactSecretReader {
  Result readExact(Request request);

  /** The original overall deadline; a future adapter must enforce a monotonic, non-extended budget. */
  interface Deadline {}

  record Request(long tenantId, String secretRef, String immutableVersion, Deadline deadline) {
    public Request {
      OwnerInput.positive(tenantId); OwnerInput.ref(secretRef); OwnerInput.version(immutableVersion);
      OwnerInput.required(deadline);
    }
    @Override public String toString() { return "ApprovalExactSecretReader.Request"; }
  }

  /**
   * Owns its bounded byte storage. Access after close must fail, close is idempotent and clears
   * owned buffers. No array, String, stream or serialization escape is exposed. The caller closes
   * the handle in every outcome; Java and client-library copies cannot be promised physically erased.
   */
  interface ExactSecretBytes extends AutoCloseable {
    int length();
    byte byteAt(int index);
    @Override void close();
  }

  sealed interface Result permits Found, Missing, Unavailable {}
  final class Found implements Result {
    private final Request request;
    private final ExactSecretBytes bytes;
    private Found(Request request, ExactSecretBytes bytes) { this.request = request; this.bytes = bytes; }
    public Request request() { return request; }
    public ExactSecretBytes bytes() { return bytes; }
    @Override public String toString() { return "ApprovalExactSecretReader.Found"; }
  }
  final class Missing implements Result {
    private Missing() {}
    public String code() { return "MISSING"; }
    @Override public String toString() { return "ApprovalExactSecretReader.Missing"; }
  }
  final class Unavailable implements Result {
    private Unavailable() {}
    public String code() { return "UNAVAILABLE"; }
    @Override public String toString() { return "ApprovalExactSecretReader.Unavailable"; }
  }

  /** Future providers must authenticate the tenant/ref/version and bound responses before FOUND. */
  static Result found(Request request, ExactSecretBytes bytes) {
    if (request == null || bytes == null) return unavailable();
    return new Found(request, bytes);
  }
  static Result missing() { return new Missing(); }
  static Result unavailable() { return new Unavailable(); }
}
