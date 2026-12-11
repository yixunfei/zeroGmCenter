package com.gmweb.questions;

import com.gmweb.questions.DashboardContract.*;
import com.gmweb.web.ApiResponse;
import jakarta.validation.Valid;
import java.security.Principal;
import org.springframework.http.HttpStatus;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

@RestController @RequestMapping("/api/data-platform/dashboards")
@PreAuthorize("@authorizationService.has(authentication, 'query:read')")
public class DashboardController {
  private final DashboardService service;
  public DashboardController(DashboardService service) { this.service = service; }

  @GetMapping
  public ApiResponse<?> list(@RequestParam long gameId, @RequestParam(defaultValue = "") String search,
      @RequestParam(defaultValue = "0") int page) {
    return ApiResponse.ok(service.list(gameId, search, page));
  }

  @GetMapping("/{id}")
  public ApiResponse<?> get(@PathVariable long id) { return ApiResponse.ok(service.get(id)); }

  @PostMapping @PreAuthorize("@authorizationService.has(authentication, 'query:manage')")
  public ApiResponse<?> create(@Valid @RequestBody Form form, Principal actor) { return ApiResponse.ok(service.save(null, form, actor.getName())); }

  @PutMapping("/{id}") @PreAuthorize("@authorizationService.has(authentication, 'query:manage')")
  public ApiResponse<?> update(@PathVariable long id, @Valid @RequestBody Form form, Principal actor) {
    return ApiResponse.ok(service.save(id, form, actor.getName()));
  }

  @DeleteMapping("/{id}") @PreAuthorize("@authorizationService.has(authentication, 'query:manage')")
  public ApiResponse<?> delete(@PathVariable long id, @RequestParam long version, Principal actor) {
    service.delete(id, version, actor.getName()); return ApiResponse.ok(null);
  }

  @PostMapping("/{id}/refresh")
  public ApiResponse<?> refresh(@PathVariable long id, Principal actor) {
    return ApiResponse.ok(service.refresh(id, actor.getName()));
  }

  @PostMapping("/{id}/cards/{cardId}/drilldown")
  public ApiResponse<?> drilldown(@PathVariable long id, @PathVariable long cardId,
      @Valid @RequestBody CardDetails details, Principal actor) {
    return ApiResponse.ok(service.drilldown(id, cardId, details, actor.getName()));
  }

  @ExceptionHandler(DashboardService.Busy.class)
  @ResponseStatus(HttpStatus.CONFLICT)
  ApiResponse<Void> refreshBusy(DashboardService.Busy failure) {
    return ApiResponse.failure("DASHBOARD_BUSY", failure.getMessage(), true);
  }

  @ExceptionHandler(DashboardService.Changed.class)
  @ResponseStatus(HttpStatus.CONFLICT)
  ApiResponse<Void> refreshChanged(DashboardService.Changed failure) {
    return ApiResponse.failure("DASHBOARD_CHANGED", failure.getMessage(), true);
  }

  /** One-click upgrade of a drifted card: re-validates against the current query definition and re-pins the version. */
  @PostMapping("/{id}/cards/{cardId}/revalidate") @PreAuthorize("@authorizationService.has(authentication, 'query:manage')")
  public ApiResponse<?> revalidateCard(@PathVariable long id, @PathVariable long cardId, Principal actor) {
    return ApiResponse.ok(service.revalidateCard(id, cardId, actor.getName()));
  }
}
