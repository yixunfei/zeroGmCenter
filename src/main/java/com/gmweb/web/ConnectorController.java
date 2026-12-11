package com.gmweb.web;

import com.gmweb.model.ConnectorBinding;
import com.gmweb.model.NotificationChannelConfig;
import com.gmweb.model.NotificationTemplate;
import com.gmweb.security.AuthorizationService;
import com.gmweb.service.ConnectorBindingService;
import com.gmweb.service.NotificationTemplateService;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.bind.annotation.*;

import java.security.Principal;
import java.util.*;

/** Connector worker and localized notification configuration API (roadmap 4.6/4.7). */
@RestController
@RequestMapping("/api/connectors")
public class ConnectorController {
  private final ConnectorBindingService bindings;
  private final NotificationTemplateService notifications;
  private final AuthorizationService authorization;

  public ConnectorController(ConnectorBindingService bindings, NotificationTemplateService notifications,
      AuthorizationService authorization) {
    this.bindings = bindings;
    this.notifications = notifications;
    this.authorization = authorization;
  }

  private void require(String permission) {
    authorization.require(SecurityContextHolder.getContext().getAuthentication(), permission);
  }

  private String actor(Principal principal) {
    return principal == null ? "system" : principal.getName();
  }

  @GetMapping
  public ApiResponse<List<ConnectorBinding>> list() {
    require("connector:read");
    return ApiResponse.ok(bindings.list());
  }

  @PostMapping
  public ApiResponse<ConnectorBinding> save(@RequestBody Map<String, Object> body, Principal principal) {
    require("connector:manage");
    return ApiResponse.ok(bindings.save(body, actor(principal)));
  }

  @GetMapping("/{id}")
  public ApiResponse<ConnectorBinding> get(@PathVariable long id) {
    require("connector:read");
    return ApiResponse.ok(bindings.get(id));
  }

  @PostMapping("/{id}/health")
  public ApiResponse<Map<String, Object>> health(@PathVariable long id, Principal principal) {
    require("connector:manage");
    return ApiResponse.ok(bindings.health(id, actor(principal)));
  }

  @PostMapping("/{id}/invoke")
  public ApiResponse<Map<String, Object>> invoke(@PathVariable long id,
      @RequestParam String action, @RequestBody(required = false) Map<String, Object> body, Principal principal) {
    require("connector:invoke");
    return ApiResponse.ok(bindings.invoke(id, action, body, actor(principal)));
  }

  @GetMapping("/notifications/channels")
  public ApiResponse<List<NotificationChannelConfig>> channels() {
    require("connector:read");
    return ApiResponse.ok(notifications.channels());
  }

  @GetMapping("/notifications/templates")
  public ApiResponse<List<NotificationTemplate>> templates() {
    require("connector:read");
    return ApiResponse.ok(notifications.templates());
  }

  @PostMapping("/notifications/templates")
  public ApiResponse<NotificationTemplate> saveTemplate(@RequestBody Map<String, Object> body, Principal principal) {
    require("connector:manage");
    return ApiResponse.ok(notifications.saveTemplate(body, actor(principal)));
  }

  @PostMapping("/notifications/send")
  public ApiResponse<Map<String, Object>> send(@RequestBody Map<String, Object> body) {
    require("connector:invoke");
    @SuppressWarnings("unchecked")
    Map<String, Object> variables = body.get("variables") instanceof Map<?, ?> raw
        ? (Map<String, Object>) raw : Map.of();
    Map<String, Object> mergedVariables = new LinkedHashMap<>(notifications.baseVariables());
    mergedVariables.putAll(variables);
    variables = mergedVariables;
    return ApiResponse.ok(notifications.notify(Objects.toString(body.get("templateKey"), null), variables,
        Objects.toString(body.get("reference"), "notification:" + UUID.randomUUID())));
  }
}
