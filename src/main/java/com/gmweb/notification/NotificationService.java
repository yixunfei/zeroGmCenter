package com.gmweb.notification;

import com.gmweb.remote.RemoteHttpClient;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/** Delivers sanitized operational events to configured webhook/IM endpoints. */
@Service
public class NotificationService {
  private final RemoteHttpClient http;
  private final String webhookUrl;
  private final String imUrl;
  private final boolean enabled;
  private final Set<String> delivered = ConcurrentHashMap.newKeySet();

  public NotificationService(RemoteHttpClient http,
      @Value("${notification.enabled:false}") boolean enabled,
      @Value("${notification.webhook.url:}") String webhookUrl,
      @Value("${notification.im.url:}") String imUrl) {
    this.http=http; this.enabled=enabled; this.webhookUrl=webhookUrl; this.imUrl=imUrl;
  }

  public void notify(NotificationMessage message) { notify(message, false); }
  public void notify(NotificationMessage message, boolean force) {
    if (!enabled && !force) return;
    String key = message.deduplicationKey() == null ? message.event()+":"+message.subject() : message.deduplicationKey();
    if (!force && !delivered.add(key)) return;
    Map<String,Object> payload = new LinkedHashMap<>();
    payload.put("event", safe(message.event())); payload.put("subject", safe(message.subject()));
    payload.put("detail", safe(message.detail())); payload.put("attributes", sanitized(message.attributes()));
    List<String> targets = new ArrayList<>(); if (!webhookUrl.isBlank()) targets.add(webhookUrl); if (!imUrl.isBlank() && !imUrl.equals(webhookUrl)) targets.add(imUrl);
    try { for (String target : targets) http.post(target, payload, Map.of("X-Idempotency-Key", key), Map.class).block(); }
    catch (RuntimeException e) { if (!force) delivered.remove(key); throw e; }
  }
  public void test(NotificationChannelType type, String subject, String detail) {
    String url = type == NotificationChannelType.IM ? imUrl : webhookUrl;
    if (url == null || url.isBlank()) throw new IllegalArgumentException("Notification channel is not configured");
    send(url, new NotificationMessage("ADMIN_TEST", "admin-test-"+UUID.randomUUID(), subject, detail, Map.of()));
  }
  private void send(String url, NotificationMessage message) {
    Map<String,Object> payload = new LinkedHashMap<>(); payload.put("event", safe(message.event())); payload.put("subject", safe(message.subject())); payload.put("detail", safe(message.detail())); payload.put("attributes", sanitized(message.attributes()));
    http.post(url, payload, Map.of("X-Idempotency-Key", message.deduplicationKey()), Map.class).block();
  }
  private String safe(String s) { if (s == null) return ""; String x=s.replaceAll("(?i)(password|secret|token|authorization|api[_-]?key)\\s*[:=]\\s*[^,; ]+", "$1=[REDACTED]"); return x.length()>2000?x.substring(0,2000):x; }
  private Map<String,Object> sanitized(Map<String,Object> input) { Map<String,Object> out=new LinkedHashMap<>(); input.forEach((k,v)->out.put(k, k!=null && k.matches("(?i).*password|.*secret|.*token|.*key|authorization.*") ? "[REDACTED]" : safe(String.valueOf(v)))); return out; }
}
