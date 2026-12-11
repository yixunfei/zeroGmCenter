package com.gmweb.support;

import com.gmweb.web.ApiResponse;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/support-tickets/{id}")
public class SupportTicketWorkflowController {
  private final SupportTicketWorkflows workflows;
  private final SupportTicketRequests requests;

  public SupportTicketWorkflowController(SupportTicketWorkflows workflows, SupportTicketRequests requests) {
    this.workflows = workflows; this.requests = requests;
  }

  @GetMapping("/workflows")
  public ResponseEntity<?> list(@PathVariable String id, @RequestParam(defaultValue = "0") String after,
      @RequestParam(defaultValue = "20") int size) { return response(workflows.list(id, after, size)); }

  @GetMapping("/workflow-options")
  public ResponseEntity<?> options(@PathVariable String id) { return response(workflows.options(id)); }

  @PostMapping("/workflows")
  public ResponseEntity<?> start(@PathVariable String id, HttpServletRequest request, @RequestHeader("Idempotency-Key") String key) {
    return response(workflows.start(id, requests.review(request), key));
  }

  private static <T> ResponseEntity<ApiResponse<T>> response(T value) {
    return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(ApiResponse.ok(value));
  }
}
