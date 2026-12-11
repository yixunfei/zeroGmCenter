package com.gmweb.model;

import jakarta.persistence.*;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;
import java.time.Instant;

@Entity
@Table(name = "tenant_lifecycle_events")
@Getter @Setter @NoArgsConstructor
public class TenantLifecycleEvent {
  @Id @GeneratedValue(strategy = GenerationType.IDENTITY)
  private Long id;
  @Column(name = "tenant_id", nullable = false)
  private Long tenantId;
  @Column(name = "event_type", nullable = false, length = 60)
  private String eventType;
  @Column(name = "from_state", length = 30)
  private String fromState;
  @Column(name = "to_state", length = 30)
  private String toState;
  @Column(length = 500)
  private String reason;
  @Column(length = 100)
  private String actor;
  @Column(name = "created_at", nullable = false)
  private Instant createdAt = Instant.now();
}
