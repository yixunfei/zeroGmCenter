package com.gmweb.model;

import jakarta.persistence.*;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.time.Instant;

/** Binds a game environment to a connector worker endpoint (roadmap 4.6). */
@Entity
@Table(name = "connector_bindings", uniqueConstraints = @UniqueConstraint(name = "uq_connector_binding", columnNames = {"tenant_id", "binding_key"}))
@Getter @Setter @NoArgsConstructor
public class ConnectorBinding {
  @Id @GeneratedValue(strategy = GenerationType.IDENTITY)
  private Long id;
  @Column(name = "tenant_id", nullable = false)
  private Long tenantId;
  @Column(name = "binding_key", nullable = false, length = 160)
  private String bindingKey;
  @Column(name = "connector_key", nullable = false, length = 120)
  private String connectorKey;
  @Column(name = "game_id")
  private Long gameId;
  @Column(name = "environment_id")
  private Long environmentId;
  @Column(name = "endpoint_url", length = 1000)
  private String endpointUrl;
  @Column(nullable = false, length = 20)
  private String protocol = "HTTP";
  @Column(name = "secret_reference_id")
  private Long secretReferenceId;
  @Column(name = "health_status", nullable = false, length = 30)
  private String healthStatus = "UNKNOWN";
  @Column(name = "last_health_at")
  private Instant lastHealthAt;
  @Column(nullable = false, length = 20)
  private String status = "DRAFT";
  @Version
  @Column(nullable = false)
  private long version;
  @Column(name = "created_at", nullable = false)
  private Instant createdAt = Instant.now();
}
