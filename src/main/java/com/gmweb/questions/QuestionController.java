package com.gmweb.questions;

import com.gmweb.questions.QuestionContract.*;
import com.gmweb.web.ApiResponse;
import jakarta.validation.Valid;
import java.security.Principal;
import java.time.Instant;
import org.springframework.http.HttpStatus;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

@RestController @RequestMapping("/api/data-platform/questions")
@PreAuthorize("@authorizationService.has(authentication, 'query:read')")
public class QuestionController {
  private final QuestionService service;
  public QuestionController(QuestionService service) { this.service = service; }
  @GetMapping public ApiResponse<?> list(@RequestParam long gameId, @RequestParam(defaultValue = "") String search, @RequestParam(defaultValue = "0") int page,
      @RequestParam(defaultValue = "false") boolean favoriteOnly,
      @RequestParam(required = false) Instant beforeTime, @RequestParam(required = false) Long beforeId) {
    return ApiResponse.ok(service.list(gameId, search, page, favoriteOnly, beforeTime, beforeId));
  }
  @GetMapping("/directory")
  public ApiResponse<?> directory(@RequestParam long gameId, @RequestParam(defaultValue = "") String search,
      @RequestParam(defaultValue = "0") int page, @RequestParam(defaultValue = "false") boolean favoriteOnly,
      @RequestParam(required = false) Visibility visibility, @RequestParam(required = false) Instant beforeTime,
      @RequestParam(required = false) Long beforeId) {
    return ApiResponse.ok(service.directory(gameId, search, page, favoriteOnly, visibility, beforeTime, beforeId));
  }
  @GetMapping("/teams") public ApiResponse<?> teams(@RequestParam long gameId) { return ApiResponse.ok(service.teams(gameId)); }
  @GetMapping("/{id}") public ApiResponse<?> get(@PathVariable long id) { return ApiResponse.ok(service.get(id)); }
  @GetMapping("/{id}/management") public ApiResponse<?> manage(@PathVariable long id) { return ApiResponse.ok(service.managed(id)); }
  @GetMapping("/{id}/plan") public ApiResponse<?> plan(@PathVariable long id) { return ApiResponse.ok(service.plan(id)); }
  /** Real reference counts of the saved question, used by the delete-impact preview and the delete guard. */
  @GetMapping("/{id}/references") public ApiResponse<?> references(@PathVariable long id) {
    return ApiResponse.ok(service.references(id));
  }
  @PostMapping @PreAuthorize("@authorizationService.has(authentication, 'query:manage')")
  public ApiResponse<?> create(@Valid @RequestBody Form form,
      @RequestHeader(value = "Idempotency-Key", required = false) String key, Principal actor) {
    return ApiResponse.ok(service.save(null, form, key, actor.getName()));
  }
  @PutMapping("/{id}") @PreAuthorize("@authorizationService.has(authentication, 'query:manage')")
  public ApiResponse<?> update(@PathVariable long id, @Valid @RequestBody Form form,
      @RequestHeader(value = "Idempotency-Key", required = false) String key, Principal actor) {
    return ApiResponse.ok(service.save(id, form, key, actor.getName()));
  }
  @PostMapping("/{id}/copy") @PreAuthorize("@authorizationService.has(authentication, 'query:manage')")
  public ApiResponse<?> copy(@PathVariable long id, @Valid @RequestBody Copy form,
      @RequestHeader("Idempotency-Key") String key, Principal actor) {
    return ApiResponse.ok(service.copy(id, form, key, actor.getName()));
  }
  @PutMapping("/{id}/sharing") @PreAuthorize("@authorizationService.has(authentication, 'query:manage')")
  public ApiResponse<?> share(@PathVariable long id, @Valid @RequestBody Sharing form, Principal actor) {
    return ApiResponse.ok(service.share(id, form, actor.getName()));
  }
  @DeleteMapping("/{id}") @PreAuthorize("@authorizationService.has(authentication, 'query:manage')")
  public ApiResponse<?> delete(@PathVariable long id, @RequestParam long version, Principal actor) {
    service.delete(id, version, actor.getName()); return ApiResponse.ok(null);
  }
  @PostMapping("/{id}/run") public ApiResponse<?> run(@PathVariable long id, @Valid @RequestBody Run request, Principal actor) {
    if (request.parameters().isEmpty()) {
      return ApiResponse.ok(service.run(id, request.version() == null ? 0 : request.version(), actor.getName()));
    }
    if (request.version() == null) throw new IllegalArgumentException("带运行参数时需要指定保存的查询版本");
    return ApiResponse.ok(service.runWithParameters(id, request.version(), request.parameters(), actor.getName()));
  }
  @PostMapping("/{id}/drilldown")
  public ApiResponse<?> drilldown(@PathVariable long id, @Valid @RequestBody GroupDetails request, Principal actor) {
    return ApiResponse.ok(service.drilldown(id, request, actor.getName()));
  }
  @PutMapping("/{id}/favorite") public ApiResponse<?> favorite(@PathVariable long id, @RequestBody Favorite request) {
    service.favorite(id, request.favorite()); return ApiResponse.ok(null);
  }
  @PutMapping("/{id}/visualization")
  public ApiResponse<?> saveVisualization(@PathVariable long id, @Valid @RequestBody QuestionContract.Visualization request, Principal actor) {
    return ApiResponse.ok(service.saveVisualization(id, request, actor.getName()));
  }
  @PutMapping("/{id}/visualization/shared")
  public ApiResponse<?> shareVisualization(@PathVariable long id, @Valid @RequestBody QuestionContract.Visualization request, Principal actor) {
    return ApiResponse.ok(service.shareVisualization(id, request, actor.getName()));
  }

  @ExceptionHandler(QuestionVersionConflictException.class)
  @ResponseStatus(HttpStatus.CONFLICT)
  public ApiResponse<Void> versionConflict(QuestionVersionConflictException failure) {
    return ApiResponse.failure("QUESTION_VERSION_CONFLICT", failure.getMessage(), false);
  }
}
