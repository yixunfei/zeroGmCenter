package com.gmweb.web;

import com.gmweb.service.SdkExecutionService;
import org.springframework.web.bind.annotation.*;
import reactor.core.publisher.Mono;
import java.util.Map;

@RestController
@RequestMapping("/api/sdk-integrations")
public class SdkIntegrationController {
  private final SdkExecutionService execution;
  public SdkIntegrationController(SdkExecutionService execution) { this.execution = execution; }
  @PostMapping("/{id}/execute")
  public Mono<ApiResponse<?>> execute(@PathVariable Long id, @RequestBody(required = false) Map<String, Object> parameters) {
    return execution.execute(id, parameters == null ? Map.of() : parameters).map(ApiResponse::ok);
  }
}
