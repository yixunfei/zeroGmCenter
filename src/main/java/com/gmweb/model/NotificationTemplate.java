package com.gmweb.model;

import jakarta.persistence.*;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.time.Instant;

/** Localized notification template with `{variable}` substitution (roadmap 4.7). */
@Entity
@Table(name = "notification_templates", uniqueConstraints = @UniqueConstraint(name = "uq_notification_template",
    columnNames = {"tenant_id", "template_key", "channel_type", "locale"}))
@Getter @Setter @NoArgsConstructor
public class NotificationTemplate {
  @Id @GeneratedValue(strategy = GenerationType.IDENTITY)
  private Long id;
  @Column(name = "tenant_id", nullable = false)
  private Long tenantId;
  @Column(name = "template_key", nullable = false, length = 120)
  private String templateKey;
  @Column(name = "channel_type", nullable = false, length = 20)
  private String channelType;
  @Column(nullable = false, length = 20)
  private String locale = "en";
  @Column(length = 300)
  private String subject;
  @Column(nullable = false, length = 8000)
  private String body;
  @Column(nullable = false)
  private boolean enabled = true;
  @Column(name = "created_at", nullable = false)
  private Instant createdAt = Instant.now();
}
