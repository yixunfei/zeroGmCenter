package com.gmweb.model;

import jakarta.persistence.*;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.time.Instant;

/** A tenant-configured notification destination on the notification_channels table (roadmap 4.7). */
@Entity
@Table(name = "notification_channels")
@Getter @Setter @NoArgsConstructor
public class NotificationChannelConfig {
  @Id @GeneratedValue(strategy = GenerationType.IDENTITY)
  private Long id;
  @Column(name = "tenant_id", nullable = false)
  private Long tenantId;
  @Column(name = "channel_type", nullable = false, length = 20)
  private String channelType;
  @Column(name = "endpoint_url", nullable = false, length = 2048)
  private String endpointUrl;
  @Column(nullable = false)
  private boolean enabled = true;
  @Column(name = "channel_name", length = 120)
  private String channelName;
  @Column(name = "secret_reference_id")
  private Long secretReferenceId;
  @Column(name = "template_json", length = 4000)
  private String templateJson;
  @Column(nullable = false, length = 20)
  private String locale = "en";
  @Column(name = "last_delivery_at")
  private Instant lastDeliveryAt;
  @Column(name = "last_failure", length = 500)
  private String lastFailure;
  @Column(name = "created_at", nullable = false)
  private Instant createdAt = Instant.now();
}
