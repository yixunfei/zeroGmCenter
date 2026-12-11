package com.gmweb.web;

import com.gmweb.service.LegacyExportApprovalReadException;
import jakarta.servlet.ServletException;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.UndeclaredThrowableException;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Map;
import java.util.Set;
import org.springframework.dao.DataAccessException;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.AuthenticationException;
import org.springframework.stereotype.Component;
import org.springframework.transaction.TransactionException;

/** Closed error vocabulary shared by the MVC boundary and the filter boundary. */
@Component
public final class LegacyExportApprovalReadErrorMapper {
  public record Result(int status, String code, String message, String reason) {}

  public ResponseEntity<ApiResponse<Void>> map(Exception failure, Authentication authentication) {
    Result result = classify(failure, authentication, true);
    ApiResponse<Void> body = result.reason() == null
        ? ApiResponse.failure(result.code(), result.message(), false)
        : ApiResponse.failure(result.code(), result.message(), false, Map.of("reason", result.reason()));
    return ResponseEntity.status(result.status()).body(body);
  }

  public Result classify(Throwable failure, Authentication authentication, boolean readReasons) {
    Throwable actual = unwrap(failure);
    if (actual instanceof AuthenticationException) return result(401, "AUTH_UNAUTHORIZED", "Authentication required");
    if (actual instanceof AccessDeniedException) {
      boolean authenticated = authentication != null && authentication.isAuthenticated()
          && !(authentication instanceof AnonymousAuthenticationToken);
      return authenticated ? result(403, "FORBIDDEN", "Permission denied")
          : result(401, "AUTH_UNAUTHORIZED", "Authentication required");
    }
    if (actual instanceof DataAccessException || actual instanceof TransactionException)
      return result(503, "LEGACY_APPROVAL_READ_UNAVAILABLE", "Legacy export approval read unavailable");
    if (readReasons && actual instanceof LegacyExportApprovalReadException read) {
      return switch (read.kind()) {
        case INVALID_REQUEST -> new Result(400, "LEGACY_APPROVAL_READ_INVALID_REQUEST",
            "Invalid legacy export approval read request", read.reason().name());
        case NOT_FOUND -> new Result(404, "LEGACY_APPROVAL_READ_NOT_FOUND",
            "Legacy export approval read not found", "NOT_FOUND");
        case CONFLICT -> new Result(409, "LEGACY_APPROVAL_READ_CONFLICT",
            "Legacy export approval read conflict", read.reason().name());
      };
    }
    return result(500, "INTERNAL_ERROR", "Internal server error");
  }

  /** Null denotes an invalid, cyclic, or over-depth transparent wrapper. */
  public Throwable unwrap(Throwable failure) {
    Set<Throwable> seen = Collections.newSetFromMap(new IdentityHashMap<>());
    Throwable current = failure;
    int depth = 0;
    while (current != null && transparent(current)) {
      if (!seen.add(current) || depth++ == 8) return null;
      current = current.getCause();
    }
    return current == null || !seen.add(current) ? null : current;
  }

  private static boolean transparent(Throwable t) {
    Class<?> type = t.getClass();
    return type == ServletException.class || type == InvocationTargetException.class
        || type == UndeclaredThrowableException.class;
  }
  private static Result result(int status, String code, String message) {
    return new Result(status, code, message, null);
  }
}
