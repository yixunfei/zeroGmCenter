package com.gmweb.web;

import com.gmweb.notification.*;
import org.springframework.web.bind.annotation.*;
import org.springframework.security.access.prepost.PreAuthorize;
import java.util.Map;

@RestController
@RequestMapping("/api/admin/notifications")
public class NotificationController {
  private final NotificationService service;
  public NotificationController(NotificationService service) { this.service=service; }
  @PreAuthorize("hasRole('ADMIN')")
  @PostMapping("/test")
  public ApiResponse<Map<String,Object>> test(@RequestBody(required=false) Map<String,Object> body) {
    NotificationChannelType type = NotificationChannelType.valueOf(String.valueOf(body == null ? "WEBHOOK" : body.getOrDefault("type", "WEBHOOK")).toUpperCase());
    service.test(type, String.valueOf(body == null ? "Notification test" : body.getOrDefault("subject", "Notification test")), String.valueOf(body == null ? "Notification channel is working" : body.getOrDefault("detail", "Notification channel is working")));
    return ApiResponse.ok(Map.of("sent", true, "type", type));
  }
}
