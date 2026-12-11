package com.gmweb.queryexecution;

import com.gmweb.questions.QuestionContract.Run;
import com.gmweb.questions.QuestionService;
import com.gmweb.routing.RoutingContract.PreviewRequest;
import com.gmweb.web.ApiResponse;
import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/data-platform")
@PreAuthorize("@authorizationService.has(authentication, 'query:read')")
public class QuerySessionController {
  private final QuerySessions sessions;
  private final QuestionService questions;

  public QuerySessionController(QuerySessions sessions, QuestionService questions) {
    this.sessions = sessions;
    this.questions = questions;
  }

  @PostMapping("/read/{dataset}/sessions")
  public ApiResponse<?> open(
      @PathVariable long dataset, @Valid @RequestBody PreviewRequest request) {
    return ApiResponse.ok(sessions.open(dataset, request, null, () -> {}));
  }

  @PostMapping("/questions/{id}/sessions")
  public ApiResponse<?> saved(@PathVariable long id, @Valid @RequestBody Run request) {
    var question = questions.snapshotForRun(id, request.version(), request.parameters());
    return ApiResponse.ok(
        sessions.open(
            question.datasetId(),
            question.definition(),
            question.stamp(),
            () -> questions.checkVersion(id, question.version())));
  }

  public record Next(@jakarta.validation.constraints.Min(0) int sequence) {}

  @PostMapping("/sessions/{token}/next")
  public ApiResponse<?> next(@PathVariable String token, @Valid @RequestBody Next request) {
    return ApiResponse.ok(sessions.next(token, request.sequence()));
  }

  @ExceptionHandler(QuerySessions.PageInProgress.class)
  @ResponseStatus(HttpStatus.CONFLICT)
  ApiResponse<Void> pageInProgress(QuerySessions.PageInProgress failure) {
    return ApiResponse.failure("QUERY_CURSOR_BUSY", failure.getMessage(), true);
  }

  @DeleteMapping("/sessions/{token}")
  public ApiResponse<?> close(@PathVariable String token) {
    sessions.close(token);
    return ApiResponse.ok(null);
  }
}
