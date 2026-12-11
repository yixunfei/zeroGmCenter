package com.gmweb.support;

import com.gmweb.web.ApiResponse;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/support-tickets")
public class SupportTicketController {
  private final SupportTicketService tickets;
  private final SupportTicketRequests requests;

  public SupportTicketController(SupportTicketService tickets, SupportTicketRequests requests) {
    this.tickets = tickets;
    this.requests = requests;
  }

  @GetMapping
  public ResponseEntity<?> list(@RequestParam(defaultValue = "") String status,
      @RequestParam(defaultValue = "0") String after, @RequestParam(defaultValue = "20") int size) {
    return response(tickets.list(status, after, size));
  }

  @PostMapping
  public ResponseEntity<?> create(HttpServletRequest request, @RequestHeader("Idempotency-Key") String key) {
    return response(tickets.create(requests.create(request), key));
  }

  @GetMapping("/{id}")
  public ResponseEntity<?> detail(@PathVariable String id) { return response(tickets.detail(id)); }

  @GetMapping("/{id}/entries")
  public ResponseEntity<?> entries(@PathVariable String id, @RequestParam(defaultValue = "0") String after,
      @RequestParam(defaultValue = "20") int size) { return response(tickets.entries(id, after, size)); }

  @PostMapping("/{id}/entries")
  public ResponseEntity<?> note(@PathVariable String id, HttpServletRequest request, @RequestHeader("Idempotency-Key") String key) {
    return response(tickets.change(id, requests.change(request, false), key));
  }

  @PostMapping("/{id}/status")
  public ResponseEntity<?> status(@PathVariable String id, HttpServletRequest request, @RequestHeader("Idempotency-Key") String key) {
    return response(tickets.change(id, requests.change(request, true), key));
  }

  private static <T> ResponseEntity<ApiResponse<T>> response(T value) {
    return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(ApiResponse.ok(value));
  }
}
