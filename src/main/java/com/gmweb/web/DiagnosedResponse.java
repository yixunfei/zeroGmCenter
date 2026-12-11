package com.gmweb.web;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.gmweb.routing.QueryDiagnosticsFactory.QueryDiagnostics;

/**
 * H07-QUERY-DIAGNOSTICS-MOUNT-IMPLEMENTATION (R1): parallel response carrier that mounts the caller-safe
 * query diagnostics document next to the unchanged unified envelope (mount design
 * {@code docs/handoff/designs/H07-QUERY-DIAGNOSTICS-MOUNT-DESIGN-r1.md} §2.3, M-2/M-3/M-4).
 *
 * <p>The first five components mirror {@link ApiResponse} component-for-component, same names and same
 * order; {@code diagnostics} is the sixth and only addition. The envelope keeps its accepted shape (M-4)
 * and the diagnostics segment is always the same top-level {@code diagnostics} field for success and
 * failure chains (M-3; the two domains never appear in one document). With a null document the serialized
 * JSON is key-for-key identical to the plain envelope ({@code NON_NULL} hides the whole segment). No
 * setter, no creator and no deserialization endpoint exists (R10 C-3); the carrier lives and dies within
 * the response assembly stack frame and never stores a reference (M-6/Z-1).</p>
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record DiagnosedResponse<T>(boolean success, T data, String message, String traceId,
    ApiResponse.ApiError error, QueryDiagnostics diagnostics) {

  @JsonProperty("success") public boolean success() { return success; }

  @JsonProperty("data") public T data() { return data; }

  @JsonProperty("message") public String message() { return message; }

  @JsonProperty("traceId") public String traceId() { return traceId; }

  @JsonProperty("error") public ApiResponse.ApiError error() { return error; }

  @JsonProperty("diagnostics") public QueryDiagnostics diagnostics() { return diagnostics; }

  /**
   * The only assembly entry: wraps an already-built envelope and passes its five components through
   * positionally (M-2); the diagnostics document may be null for a no-diagnosis response.
   */
  public static <T> DiagnosedResponse<T> attach(ApiResponse<T> envelope, QueryDiagnostics diagnostics) {
    return new DiagnosedResponse<>(envelope.success(), envelope.data(), envelope.message(),
        envelope.traceId(), envelope.error(), diagnostics);
  }
}
