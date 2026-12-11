package com.gmweb.web;

import com.gmweb.service.DataSourceExecutionService;
import org.springframework.web.bind.annotation.*;
import reactor.core.publisher.Mono;

import java.util.Map;

@RestController
@RequestMapping("/api/data-sources")
public class DataSourceController {
  private final DataSourceExecutionService execution;
  public DataSourceController(DataSourceExecutionService execution) { this.execution = execution; }
  @PostMapping("/{id}/execute")
  public Mono<ApiResponse<?>> execute(@PathVariable Long id, @RequestBody(required = false) Map<String, Object> parameters) {
    return execution.execute(id, parameters == null ? Map.of() : parameters).map(ApiResponse::ok);
  }
}
