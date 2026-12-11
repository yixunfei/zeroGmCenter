package com.gmweb.notification;

import java.util.Map;
public record NotificationMessage(String event, String deduplicationKey, String subject, String detail, Map<String,Object> attributes) {
  public NotificationMessage { attributes = attributes == null ? Map.of() : Map.copyOf(attributes); }
}
