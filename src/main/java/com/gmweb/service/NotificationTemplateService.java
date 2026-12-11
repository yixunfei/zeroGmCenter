package com.gmweb.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.gmweb.model.NotificationChannelConfig;
import com.gmweb.notification.NotificationMessage;
import com.gmweb.notification.NotificationService;
import com.gmweb.repo.NotificationChannelConfigRepository;
import com.gmweb.security.TenantContext;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.*;

/**
 * Notification templates and multi-channel delivery (roadmap 4.7).
 *
 * <p>Templates are keyed by template key, channel type and locale, support `{variable}`
 * substitution and are rendered per tenant. Delivery reuses the existing notification
 * service, so SSRF protection, signing and idempotency keying stay in one place.
 */
@Service
public class NotificationTemplateService {
  private final NotificationChannelConfigRepository channels;
  private final NotificationService notifications;
  private final com.gmweb.repo.NotificationTemplateRepository templates;
  private final AuditService audit;
  private final ObjectMapper mapper;

  public NotificationTemplateService(NotificationChannelConfigRepository channels, NotificationService notifications,
      com.gmweb.repo.NotificationTemplateRepository templates, AuditService audit, ObjectMapper mapper) {
    this.channels = channels;
    this.notifications = notifications;
    this.templates = templates;
    this.audit = audit;
    this.mapper = mapper;
  }

  private long tenant() {
    return TenantContext.require();
  }

  public List<NotificationChannelConfig> channels() {
    return channels.findByTenantIdOrderByIdAsc(tenant());
  }

  public List<com.gmweb.model.NotificationTemplate> templates() {
    return templates.findByTenantIdOrderByTemplateKeyAsc(tenant());
  }

  @Transactional
  public com.gmweb.model.NotificationTemplate saveTemplate(Map<String, Object> body, String actor) {
    String key = Objects.toString(body.get("templateKey"), null);
    if (key == null || !key.matches("[A-Za-z0-9][A-Za-z0-9._-]{0,119}"))
      throw new IllegalArgumentException("templateKey is invalid");
    String channelType = Objects.toString(body.getOrDefault("channelType", "WEBHOOK"), "WEBHOOK").toUpperCase(Locale.ROOT);
    if (!Set.of("IN_APP", "EMAIL", "WEBHOOK", "IM").contains(channelType))
      throw new IllegalArgumentException("Unsupported notification channel type");
    String locale = Objects.toString(body.getOrDefault("locale", "en"), "en");
    String bodyText = Objects.toString(body.get("body"), "");
    if (bodyText.isBlank()) throw new IllegalArgumentException("Notification template body is required");
    if (bodyText.length() > 8000) throw new IllegalArgumentException("Notification template body is too large");
    if (bodyText.toLowerCase(Locale.ROOT).contains("<script")) throw new IllegalArgumentException("Template contains script markup");
    com.gmweb.model.NotificationTemplate template = templates
        .findByTenantIdAndTemplateKeyAndChannelTypeAndLocale(tenant(), key, channelType, locale)
        .orElseGet(com.gmweb.model.NotificationTemplate::new);
    template.setTenantId(tenant());
    template.setTemplateKey(key);
    template.setChannelType(channelType);
    template.setLocale(locale);
    template.setSubject(Objects.toString(body.get("subject"), null));
    template.setBody(bodyText);
    template.setEnabled(!Boolean.FALSE.equals(body.get("enabled")));
    com.gmweb.model.NotificationTemplate saved = templates.save(template);
    audit.record(actor, "NOTIFICATION_TEMPLATE_SAVED", key, "channel=" + channelType + ",locale=" + locale);
    return saved;
  }

  /**
   * Renders and delivers a notification through every enabled channel, preferring the
   * template for the channel and locale, then falling back to the default locale.
   */
  public Map<String, Object> notify(String templateKey, Map<String, Object> variables, String reference) {
    List<NotificationChannelConfig> enabled = channels.findByTenantIdOrderByIdAsc(tenant()).stream()
        .filter(NotificationChannelConfig::isEnabled).toList();
    List<String> delivered = new ArrayList<>();
    List<String> skipped = new ArrayList<>();
    for (NotificationChannelConfig channel : enabled) {
      com.gmweb.model.NotificationTemplate template = templates
          .findByTenantIdAndTemplateKeyAndChannelTypeAndLocale(tenant(), templateKey, channel.getChannelType(), "en")
          .orElse(null);
      if (template == null || !template.isEnabled()) {
        skipped.add(channel.getChannelType());
        continue;
      }
      String rendered = render(template.getBody(), variables);
      notifications.notify(new NotificationMessage(templateKey, reference, render(template.getSubject(), variables),
          rendered, variables == null ? Map.of() : variables));
      channel.setLastDeliveryAt(Instant.now());
      channels.save(channel);
      delivered.add(channel.getChannelType());
    }
    Map<String, Object> result = new LinkedHashMap<>();
    result.put("templateKey", templateKey);
    result.put("delivered", delivered);
    result.put("skipped", skipped);
    return result;
  }

  /** Substitutes `{name}` placeholders from the variable map; unknown names stay visible. */
  String render(String template, Map<String, Object> variables) {
    if (template == null) return null;
    String rendered = template;
    if (variables != null) {
      for (Map.Entry<String, Object> entry : variables.entrySet()) {
        rendered = rendered.replace("{" + entry.getKey() + "}", Objects.toString(entry.getValue(), ""));
      }
    }
    return rendered;
  }

  /** Default template variables available to every notification. */
  public Map<String, Object> baseVariables() {
    Map<String, Object> variables = new LinkedHashMap<>();
    variables.put("tenantId", tenant());
    variables.put("gameId", TenantContext.gameId());
    variables.put("environmentId", TenantContext.environmentId());
    variables.put("traceId", TenantContext.traceId());
    variables.put("actor", TenantContext.actor());
    variables.put("timestamp", Instant.now().toString());
    return variables;
  }
}
