package com.gmweb.routing;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.gmweb.routing.JoinContract.JoinType;
import com.gmweb.routing.QueryDiagnosticsFactory.QueryDiagnostics;
import com.gmweb.web.ApiResponse;
import com.gmweb.web.DiagnosedResponse;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.security.Principal;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;

@RestController
@RequestMapping("/api/data-platform/joins")
@PreAuthorize("@authorizationService.has(authentication, 'query:read')")
public class JoinQueryController {
  private final JoinQueryService queries;
  private final JoinRequestDecoder decoder;

  public JoinQueryController(JoinQueryService queries, ObjectMapper mapper) {
    this.queries = queries;
    this.decoder = new JoinRequestDecoder(mapper);
  }

  public record Result(String joinId, String state, JoinType joinType, List<String> columns,
      List<Map<String, Object>> rows, String completeness, boolean exportable) {}

  @PostMapping(value = "/{requestId}", consumes = MediaType.APPLICATION_JSON_VALUE)
  public DiagnosedResponse<Result> execute(@PathVariable UUID requestId, Principal actor, HttpServletRequest request)
      throws IOException {
    var result = queries.execute(requestId, actor.getName(), decoder.read(request.getInputStream()));
    var view = new Result(result.joinId(), result.state(), result.joinType(),
        result.columns().stream().map(JoinPlan.OutputColumn::identity).toList(), result.rows(),
        result.completeness(), result.exportable());
    return DiagnosedResponse.attach(ApiResponse.ok(view), QueryDiagnosticsFactory.forJoinExecute(result));
  }

  @DeleteMapping("/{requestId}")
  public ApiResponse<Boolean> cancel(@PathVariable UUID requestId, Principal actor) {
    return ApiResponse.ok(queries.cancel(requestId, actor.getName()));
  }

  @ExceptionHandler(JoinRejection.class)
  ResponseEntity<DiagnosedResponse<Void>> rejected(JoinRejection failure) {
    return failure(failure.code(), failure.getMessage(), protectedFailure(failure.code())
        ? null : QueryDiagnosticsFactory.forJoinPlanRejection(failure));
  }

  @ExceptionHandler(JoinDescribeFailure.class)
  ResponseEntity<DiagnosedResponse<Void>> describeFailed(JoinDescribeFailure failure) {
    return failure(failure.code(), failure.getMessage(), protectedFailure(failure.code())
        ? null : QueryDiagnosticsFactory.forJoinDescribeFailure(failure));
  }

  @ExceptionHandler(JoinExecuteFailure.class)
  ResponseEntity<DiagnosedResponse<Void>> executeFailed(JoinExecuteFailure failure) {
    return failure(failure.code(), failure.getMessage(), protectedFailure(failure.code())
        ? null : QueryDiagnosticsFactory.forJoinExecuteFailure(failure));
  }

  @ExceptionHandler(AccessDeniedException.class)
  ResponseEntity<DiagnosedResponse<Void>> forbidden() {
    return failure(JoinRejection.Code.FORBIDDEN.code(), JoinRejection.Code.FORBIDDEN.message(), null);
  }

  @ExceptionHandler(MethodArgumentTypeMismatchException.class)
  ResponseEntity<DiagnosedResponse<Void>> invalidId() {
    return failure(JoinRejection.Code.REQUEST_INVALID.code(), JoinRejection.Code.REQUEST_INVALID.message(), null);
  }

  @ExceptionHandler(JoinQueryService.Busy.class)
  ResponseEntity<DiagnosedResponse<Void>> busy(JoinQueryService.Busy failure) {
    return ResponseEntity.status(HttpStatus.CONFLICT).body(DiagnosedResponse.attach(
        ApiResponse.failure("JOIN_BUSY", failure.getMessage(), true), null));
  }

  @ExceptionHandler({RuntimeException.class, IOException.class})
  ResponseEntity<DiagnosedResponse<Void>> unexpected() {
    return ResponseEntity.internalServerError().body(DiagnosedResponse.attach(
        ApiResponse.failure("INTERNAL_ERROR", "关联查询暂时无法执行", false), null));
  }

  private static boolean protectedFailure(String code) {
    return "JOIN_FORBIDDEN".equals(code) || "JOIN_REVOKED".equals(code) || "JOIN_REBINDED".equals(code);
  }

  private static ResponseEntity<DiagnosedResponse<Void>> failure(String code, String message, QueryDiagnostics diagnostics) {
    HttpStatus status = switch (code) {
      case "JOIN_FORBIDDEN", "JOIN_REVOKED" -> HttpStatus.FORBIDDEN;
      case "JOIN_NOT_FOUND" -> HttpStatus.NOT_FOUND;
      case "JOIN_REBINDED", "JOIN_CANCELLED", "JOIN_BUDGET", "JOIN_INPUT_INCOMPLETE", "JOIN_SCHEMA_DRIFT" -> HttpStatus.CONFLICT;
      case "JOIN_SOURCE_FAILED" -> HttpStatus.BAD_GATEWAY;
      case "JOIN_TIMEOUT" -> HttpStatus.GATEWAY_TIMEOUT;
      default -> HttpStatus.BAD_REQUEST;
    };
    return ResponseEntity.status(status).body(DiagnosedResponse.attach(ApiResponse.failure(code, message, false), diagnostics));
  }
}
