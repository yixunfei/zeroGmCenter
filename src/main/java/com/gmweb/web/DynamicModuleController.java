package com.gmweb.web;

import com.gmweb.service.DynamicApiExecutionService;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import org.springframework.web.bind.annotation.*;
import reactor.core.publisher.Mono;

import java.security.Principal;
import java.util.Map;
import java.util.UUID;

@RestController
@RequestMapping("/api/modules")
public class DynamicModuleController {
  private final DynamicApiExecutionService execution; private final com.gmweb.security.AuthorizationService authorization;

  public DynamicModuleController(DynamicApiExecutionService execution,com.gmweb.security.AuthorizationService authorization) {
    this.execution = execution; this.authorization=authorization;
  }

  @PostMapping("/{moduleKey}/execute")
  public Mono<ApiResponse<?>> execute(@PathVariable @NotBlank String moduleKey,
                                      @Valid @RequestBody(required = false) ExecuteRequest request,
                                      @RequestHeader(value = "X-Idempotency-Key", required = false) String idempotencyKey,
                                      Principal principal) {
    requireExecution();
    Map<String, Object> input = request == null || request.parameters == null ? Map.of() : request.parameters;
    String key = idempotencyKey == null || idempotencyKey.isBlank() ? UUID.randomUUID().toString() : idempotencyKey;
    return execution.execute(moduleKey, input, key)
        .switchIfEmpty(Mono.error(new IllegalArgumentException("No published API is available for module: " + moduleKey)))
        .map(result -> ApiResponse.ok(result));
  }

  @PostMapping("/{moduleKey}/read")
  public Mono<ApiResponse<?>> read(@PathVariable @NotBlank String moduleKey,
      @Valid @RequestBody(required = false) ExecuteRequest request) {
    requireExecution();
    Map<String, Object> input = request == null || request.parameters == null ? Map.of() : request.parameters;
    return execution.read(moduleKey, input).map(ApiResponse::ok);
  }

  private void requireExecution() {
    authorization.require(org.springframework.security.core.context.SecurityContextHolder.getContext().getAuthentication(),
        "module:execute");
  }

  public static class ExecuteRequest {
    public Map<String, Object> parameters;
  }
}
